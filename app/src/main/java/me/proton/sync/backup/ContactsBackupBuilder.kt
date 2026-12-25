package me.proton.sync.backup

import ezvcard.VCard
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
import java.io.OutputStream

/**
 * Read-only exporter: fetches a Proton account's contacts straight from the server,
 * decrypts every card, and serializes them into a single multi-vCard `.vcf`.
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
 *
 * One contact after the other goes into the file, one page of the export at a time in memory (2.3.2, B-047): the photos
 * alone of a few hundred contacts are more than the app may hold, once as Proton's cards, once as vCards and once as text.
 */
class ContactsBackupBuilder internal constructor(
    private val apiClient: ProtonApiClient,
    private val contactDecryptor: ContactDecryptor,
    private val patience: BackupPatience = BackupPatience(),
) {
    data class VcfResult(val count: Int, val attempted: Int, val fetchFailed: Boolean)

    /** The account's contacts, written into [file]. */
    internal suspend fun buildVcf(accountName: String, file: BackupPart): VcfResult = file.write().use { buildVcf(accountName, it) }

    private suspend fun buildVcf(accountName: String, out: OutputStream): VcfResult {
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

        // 2) Bulk export → card payloads, each contact written as its page comes. Whoever the list does not name is left
        // out, unless the list is no answer to who there is.
        val listed = !fetchFailed && ids.isNotEmpty()
        val seen = HashSet<String>()
        var written = 0
        var unwritable = 0
        fun take(id: String, cards: List<ContactCard>) {
            if ((listed && id !in ids) || !seen.add(id)) return
            val card = cardOf(accountName, id, cards) ?: return
            val text = textOf(id, card)
            if (text == null) unwritable++ else {
                out.write(text.toByteArray(Charsets.UTF_8))
                written++
            }
        }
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
            details.forEach { take(it.id, it.cards) }
            if (details.size < 50) break
            exportPage++
            // Not with a list that broke off: the export may hold the rest of it.
            if (listed && seen.containsAll(ids)) break
        }

        // 3) Individual-fetch fallback for any IDs the export missed.
        val missed = ids.filter { it !in seen }
        if (missed.isNotEmpty()) {
            SyncLog.i(TAG, "Export missed ${missed.size} contact(s); fetching individually for backup")
            for (id in missed) {
                val contact = try {
                    val answer = patience.ask { apiClient.getContact(accountName, id) }
                    // Deleted on Proton since the list was read: nothing is missing.
                    if (BackupPatience.isGone(answer)) ids.remove(id)
                    answer.body()?.contact
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SyncLog.d(TAG, "getContact $id failed: ${e.message}")
                    null
                }
                contact?.let { take(id, it.cards) }
            }
        }

        // What the export missed came one by one above, or is counted below; without the list only the export says who there is.
        if (exportFailed && ids.isEmpty()) fetchFailed = true
        // If the metadata list hiccuped but export returned data, the export's ids too.
        val attempted = if (listed) ids.size else (ids + seen).size

        val failed = attempted - written
        if (failed > 0 || fetchFailed) {
            SyncLog.w(TAG, "Backup INCOMPLETE: contacts $written/$attempted backed up " +
                "($failed left out, $unwritable of them unwritable, fetchFailed=$fetchFailed) - " +
                "locked keys, a network error, or a card ez-vcard refuses to write")
        } else {
            SyncLog.i(TAG, "Backup: contacts → $written vCard(s)")
        }
        return VcfResult(written, attempted, fetchFailed)
    }

    /** The contact [id] as the file gets it, or null where its cards cannot be read. Logs the id, never anybody's name. */
    private fun cardOf(accountName: String, id: String, cards: List<ContactCard>): VCard? = try {
        VCardText.read(contactDecryptor.decryptAndMergeCards(accountName, id, cards))
            ?.let { withPhotosAsImages(WebOrganization.inVCardsForm(WebAddress.inVCardsForm(it))) }
    } catch (e: Exception) {
        SyncLog.d(TAG, "Skipping undecryptable contact $id in backup: ${e.javaClass.simpleName}")
        null
    }

    /**
     * Serialises one card, so that one bad card never costs the user all the others.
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
     * because nothing is written to the folder until every builder has finished. A user reported exactly
     * that, and the message that would have named the offending
     * property had already been thrown away.
     *
     * So each card gets a second chance, repaired ([VCardRepair]), before giving up on somebody's contact; one that is left
     * out is named by its id in the log and counted, so a partial run is reported as partial instead of passing for whole.
     */
    private fun textOf(id: String, card: VCard): String? {
        val one = VCardRepair.write(card)
        val refusal = one.refusal?.let { "${it.javaClass.simpleName}: ${it.message}" }
        if (one.text == null) {
            SyncLog.w(TAG, "Contact $id cannot be written as a vCard even after ${one.repairs} repair(s) " +
                "and was left out of the backup: $refusal")
        } else if (refusal != null) {
            SyncLog.w(TAG, "Contact $id needed ${one.repairs} property name repair(s) to be written ($refusal); " +
                "the contact is backed up, the offending property name is not verbatim")
        }
        return one.text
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
