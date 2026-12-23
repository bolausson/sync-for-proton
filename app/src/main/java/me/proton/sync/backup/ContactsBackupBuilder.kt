package me.proton.sync.backup

import ezvcard.VCard
import me.proton.sync.SecretFields
import me.proton.sync.SyncLog
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.exportContacts
import me.proton.sync.api.protonErrorSuffix
import me.proton.sync.api.models.ContactCard
import me.proton.sync.api.models.ContactDetail
import me.proton.sync.api.models.ContactMeta
import me.proton.sync.contacts.ContactsMapper
import me.proton.sync.contacts.VCardText
import me.proton.sync.contacts.WebAddress
import me.proton.sync.contacts.WebOrganization
import me.proton.sync.crypto.ContactDecryptor

/**
 * Read-only exporter: fetches a Proton account's contacts straight from the server,
 * decrypts every card, and serializes them into a single multi-vCard `.vcf` string.
 *
 * Reuses the exact production path: the metadata list ([ProtonApiClient.getContacts])
 * for the authoritative ID set, the bulk export ([ProtonApiClient.exportContacts]) for
 * the card payloads, and an **individual-fetch fallback** ([ProtonApiClient.getContact])
 * for any contact the export endpoint misses. Without it the backup would
 * silently drop contacts. Decryption is [ContactDecryptor.decryptAndMergeCards], and the card is
 * read as the sync reads it ([VCardText.read]); an address Proton web keeps as one list goes into the
 * file in vCard's own form, which other programs read ([WebAddress.inVCardsForm]).
 *
 * Photos are kept at full resolution as decrypted (no Android display-resize) for a
 * faithful backup.
 */
class ContactsBackupBuilder internal constructor(
    private val apiClient: ProtonApiClient,
    private val contactDecryptor: ContactDecryptor,
    private val patience: BackupPatience = BackupPatience(),
) {
    data class VcfResult(val vcf: String, val count: Int, val attempted: Int, val fetchFailed: Boolean) {
        /** The counts only, never the contacts (2.2.10, B-117). */
        override fun toString(): String =
            "VcfResult(vcf=${SecretFields.shown(vcf)}, count=$count, attempted=$attempted, fetchFailed=$fetchFailed)"
    }

    suspend fun buildVcf(accountName: String): VcfResult {
        patience.account = accountName
        var fetchFailed = false
        // 1) Authoritative ID set from the metadata list.
        val ids = LinkedHashSet<String>()
        var page = 0
        while (true) {
            val r = try {
                patience.ask { apiClient.getContacts(accountName, page, 100) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "getContacts page $page failed: ${e.message}"); fetchFailed = true; break
            }
            if (!r.isSuccessful) {
                SyncLog.w(TAG, "getContacts page $page: HTTP ${r.code()}${r.protonErrorSuffix()}"); fetchFailed = true; break
            }
            val metas: List<ContactMeta>? = r.body()?.contacts
            if (metas == null) {
                SyncLog.w(TAG, "getContacts page $page answered without its list"); fetchFailed = true; break
            }
            metas.forEach { ids.add(it.id) }
            if (metas.size < 100) break
            page++
        }

        // 2) Bulk export → card payloads, keyed by id.
        val cardsById = HashMap<String, List<ContactCard>>()
        var exportPage = 0
        var exportFailed = false
        while (true) {
            val r = try {
                patience.ask { apiClient.exportContacts(accountName, exportPage, 50) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "exportContacts page $exportPage failed: ${e.message}"); exportFailed = true; break
            }
            if (!r.isSuccessful) {
                SyncLog.w(TAG, "exportContacts page $exportPage: HTTP ${r.code()}${r.protonErrorSuffix()}"); exportFailed = true; break
            }
            val details: List<ContactDetail>? = r.body()?.contacts
            if (details == null) {
                SyncLog.w(TAG, "exportContacts page $exportPage answered without its list"); exportFailed = true; break
            }
            details.forEach { cardsById[it.id] = it.cards }
            if (details.size < 50) break
            exportPage++
            // Not with a list that broke off: the export may hold the rest of it.
            if (!fetchFailed && ids.isNotEmpty() && cardsById.keys.containsAll(ids)) break
        }

        // 3) Individual-fetch fallback for any IDs the export missed.
        val missed = ids.filter { it !in cardsById }
        if (missed.isNotEmpty()) {
            SyncLog.i(TAG, "Export missed ${missed.size} contact(s); fetching individually for backup")
            for (id in missed) {
                try {
                    val answer = patience.ask { apiClient.getContact(accountName, id) }
                    // Deleted on Proton since the list was read: nothing is missing.
                    if (BackupPatience.isGone(answer)) ids.remove(id)
                    answer.body()?.contact?.let { cardsById[id] = it.cards }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SyncLog.d(TAG, "getContact $id failed: ${e.message}")
                }
            }
        }

        // What the export missed came one by one above, or is counted below; without the list only the export says who there is.
        if (exportFailed && ids.isEmpty()) fetchFailed = true
        // If the metadata list hiccuped but export returned data, the export's ids too.
        val orderedIds = if (fetchFailed || ids.isEmpty()) (ids + cardsById.keys).toList() else ids.toList()

        // 4) Decrypt → parse → collect. Ids travel with the cards so a later failure can name
        // the contact without logging anybody's name.
        val vcards = ArrayList<Pair<String, VCard>>(orderedIds.size)
        for (id in orderedIds) {
            val cards = cardsById[id] ?: continue
            try {
                val merged = contactDecryptor.decryptAndMergeCards(accountName, id, cards)
                VCardText.read(merged)?.let { vcards.add(id to withPhotosAsImages(WebOrganization.inVCardsForm(WebAddress.inVCardsForm(it)))) }
            } catch (e: Exception) {
                SyncLog.d(TAG, "Skipping undecryptable contact $id in backup: ${e.javaClass.simpleName}")
            }
        }

        val (vcf, unwritable) = writeVcf(vcards)
        val failed = orderedIds.size - vcards.size + unwritable
        val written = vcards.size - unwritable
        if (failed > 0 || fetchFailed) {
            SyncLog.w(TAG, "Backup INCOMPLETE: contacts $written/${orderedIds.size} backed up " +
                "($failed left out, $unwritable of them unwritable, fetchFailed=$fetchFailed) - " +
                "locked keys, a network error, or a card ez-vcard refuses to write")
        } else {
            SyncLog.i(TAG, "Backup: contacts → $written vCard(s)")
        }
        return VcfResult(vcf, written, orderedIds.size, fetchFailed)
    }

    /**
     * Serialises the cards, and never lets one bad card cost the user all the others.
     *
     * ez-vcard validates on WRITE what it does not validate on READ. `VObjectWriter.validate`
     * throws IllegalArgumentException for a property name holding a character it dislikes or
     * starting with whitespace, for a group name the same, for a parameter with a null name, and
     * for a parameter value containing an invalid character ([VCardText] writes those escaped since
     * 2.2.10). Its reader checks none of that, so a card Proton stores and that parses perfectly
     * here can still throw on the way out.
     *
     * That throw used to escape buildVcf, escape runBackup and land in the worker's catch-all,
     * which recorded the four words "Backup failed: IllegalArgumentException". Every scheduled
     * backup for that account then failed, deterministically, and took the CALENDARS down with it,
     * because nothing is written to disk until every builder has finished. A user reported exactly
     * that, and the message that would have named the offending
     * property had already been thrown away.
     *
     * The batch write stays the fast path: one writer, one pass, unchanged for everyone whose
     * contacts are fine. Only when it throws do we write card by card, which costs a second pass
     * but isolates the offender, names its id in the log, and lets the rest through. The skipped
     * count feeds `incomplete`, so a partial run is reported as partial instead of passing for whole.
     */
    private fun writeVcf(cards: List<Pair<String, VCard>>): Pair<String, Int> {
        if (cards.isEmpty()) return "" to 0
        try {
            return VCardText.of(cards.map { it.second }) to 0
        } catch (e: Exception) {
            SyncLog.w(TAG, "vCard write failed for the whole set (${e.javaClass.simpleName}: ${e.message}); " +
                "retrying one contact at a time to find the bad card")
        }
        val sb = StringBuilder()
        var skipped = 0
        for ((id, card) in cards) {
            // With a second chance, repaired, before giving up on somebody's contact.
            val one = VCardRepair.write(card)
            val refusal = one.refusal?.let { "${it.javaClass.simpleName}: ${it.message}" }
            if (one.text == null) {
                skipped++
                SyncLog.w(TAG, "Contact $id cannot be written as a vCard even after ${one.repairs} repair(s) " +
                    "and was left out of the backup: $refusal")
                continue
            }
            sb.append(one.text)
            if (refusal != null) {
                SyncLog.w(TAG, "Contact $id needed ${one.repairs} property name repair(s) to be written ($refusal); " +
                    "the contact is backed up, the offending property name is not verbatim")
            }
        }
        return sb.toString() to skipped
    }

    companion object {
        private const val TAG = "ContactsBackup"
    }
}

/**
 * [card] with each photo Proton web kept from a vCard 3 file, its Base64 text alone (ContactsMapper.isPlainImage), as the image
 * vCard 4 has (2.2.11, B-127): other programs take that text for a link, and show no photo.
 */
internal fun withPhotosAsImages(card: VCard): VCard = card.apply {
    photos.forEachIndexed { i, photo ->
        if (!ContactsMapper.isPlainImage(photo)) return@forEachIndexed
        val image = ContactsMapper.imageOf(photo) ?: return@forEachIndexed
        val type = when {
            image[0] == 0x89.toByte() -> ezvcard.parameter.ImageType.PNG
            image[0] == 'G'.code.toByte() -> ezvcard.parameter.ImageType.GIF
            else -> ezvcard.parameter.ImageType.JPEG
        }
        photos[i] = ezvcard.property.Photo(image, type).apply {
            group = photo.group
            ezvcard.parameter.VCardParameters(photo.parameters).forEach { (name, values) ->
                if (!name.equals("ENCODING", true) && !name.equals("TYPE", true) && !name.equals("VALUE", true)) parameters.putAll(name, values)
            }
        }
    }
}
