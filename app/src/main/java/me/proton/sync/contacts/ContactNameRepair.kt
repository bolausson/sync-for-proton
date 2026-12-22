package me.proton.sync.contacts

import android.accounts.Account
import ezvcard.VCard
import me.proton.sync.SecretFields
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.exportContacts
import me.proton.sync.api.models.ContactCard
import me.proton.sync.api.models.UpdateContactRequest
import me.proton.sync.api.protonErrorSuffix
import me.proton.sync.crypto.ContactCardSignature
import me.proton.sync.crypto.ContactDecryptor
import me.proton.sync.crypto.KeyManager
import me.proton.sync.db.daos.ContactSyncDao
import me.proton.sync.db.entities.ContactSyncEntity
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Finds and removes structured names that Android invented and an earlier upload sent to Proton.
 *
 * Android's contacts provider completes any name it is given. A Proton contact called
 * `someone@example.com` with no structured name came back from the provider as
 * given=`someone@example`, family=`com`, and the upload wrote that to Proton as a real `N`. On real
 * accounts, contacts had already acquired a surname that was really a domain suffix.
 *
 * [ContactsSyncAdapter.stripInventedName] stops it happening again. This cleans up what already
 * happened, and it is the only part of the fix that writes to Proton, so it never runs on its own.
 */
class ContactNameRepair(
    private val apiClient: ProtonApiClient,
    private val contactDecryptor: ContactDecryptor,
    private val sessionManager: AccountSessionManager,
    private val keyManager: KeyManager,
) {

    /** One contact whose surname was manufactured from its email address. */
    data class Finding(
        val protonId: String,
        val displayName: String,
        val given: String,
        val family: String,
    ) {
        /** How the invented name reads, for the confirmation list. */
        val inventedName: String get() = "$given / $family"

        /** The contact's id only, never its names (2.2.10, B-117): the confirmation list reads [inventedName]. */
        override fun toString(): String =
            "Finding(protonId=$protonId, displayName=${SecretFields.shown(displayName)}, given=${SecretFields.shown(given)}, " +
                "family=${SecretFields.shown(family)})"
    }

    data class Outcome(val repaired: Int, val failed: Int)

    /**
     * Reads every contact and reports the ones carrying a manufactured name. Writes nothing.
     *
     * The test is deliberately narrow. A contact qualifies only when its display name is an email
     * address and its first and last name reassemble into exactly that address, which is the
     * signature of the provider having split it. Anything a person typed fails that test, so a real
     * name is never mistaken for an invented one.
     */
    suspend fun scan(account: Account, onProgress: suspend (Int, Int) -> Unit): List<Finding> {
        unlock(account)
        val cards = fetchAllCards(account.name, allContactIds(account.name))
        val findings = mutableListOf<Finding>()
        var seen = 0
        for ((protonId, list) in cards) {
            coroutineContext.ensureActive()
            seen++
            onProgress(seen, cards.size)
            val vCard = decode(account.name, protonId, list)?.vCard
            if (vCard == null) {
                // The same partial-read trap fetchAllCards guards against, one layer down. Skipping
                // an unreadable card and then reporting a count made "no invented names found" mean
                // "none among the ones that happened to decrypt", which reads as a clean bill of
                // health for an account that was never fully examined.
                throw Incomplete("Contact $protonId could not be decrypted; the scan cannot say the account is clean")
            }
            val finding = inventedName(protonId, vCard)
            if (finding != null) findings += finding
        }
        SyncLog.i(TAG, "Name repair scan for ${account.name}: ${findings.size} of ${cards.size} carry an invented name")
        return findings
    }

    /**
     * Re-uploads each contact with its structured name removed and everything else untouched.
     *
     * @param dao updated for every contact repaired. Without that the mapping still says the server
     *   has a structured name, `stripInventedName` bails on its first line, and the next local edit
     *   sends the invented name straight back: the repair would quietly undo itself.
     */
    suspend fun repair(account: Account, findings: List<Finding>, dao: ContactSyncDao): Outcome {
        unlock(account)
        var repaired = 0
        var failed = 0
        for (finding in findings) {
            coroutineContext.ensureActive()
            try {
                val detail = apiClient.getContact(account.name, finding.protonId).body()?.contact
                val copy = detail?.cards?.let { decode(account.name, finding.protonId, it) }
                if (copy == null || inventedName(finding.protonId, copy.vCard) == null) {
                    // Changed under us since the scan; leave it alone rather than guess.
                    failed++
                    continue
                }
                // It signs Proton's whole copy again, its KEY and X-PM-* included: only when every card that holds some
                // verified (2.2.10, B-120; leavesKeyFieldsAlone says why such a contact is left alone).
                if (leavesKeyFieldsAlone(account.name, finding.protonId, copy.keyFieldCards)) {
                    failed++
                    continue
                }
                val vCard = copy.vCard
                vCard.structuredName = null
                // The repair changes the name only: the card keeps the UID Proton stores for it.
                vCard.uid = ezvcard.property.Uid(uploadUidFor(detail?.uid, vCard.uid?.value))
                val cards = try {
                    contactDecryptor.encryptContactCards(account.name, VCardText.of(vCard))
                } catch (e: ContactDecryptor.EncryptionUnavailable) {
                    // Counted as left alone rather than uploaded unencrypted. This runs over many
                    // contacts at once, from a tool that promises only to remove a name.
                    SyncLog.w(TAG, "Not repairing ${finding.protonId} unencrypted: ${e.message}")
                    failed++
                    continue
                }
                val response = apiClient.updateContact(
                    account.name, finding.protonId, UpdateContactRequest(cards = cards)
                )
                if (response.isSuccessful) {
                    repaired++
                    // The server no longer has a structured name for this contact, so the record
                    // has to say so or the upload guard will not protect it.
                    dao.getByProtonId(account.name, finding.protonId)?.let { row ->
                        dao.upsert(
                            recordAfterRepair(
                                row, vCard.formattedName?.value, detail?.modifyTime ?: 0L,
                                ContactRecordTimes.modifyTimeOf(response.body())
                            )
                        )
                    }
                } else {
                    // The Code only: a refused card write can quote the card.
                    SyncLog.w(
                        TAG,
                        "Name repair update refused for ${finding.protonId}: HTTP ${response.code()}${response.protonErrorSuffix(withError = false)}"
                    )
                    failed++
                }
            } catch (e: Exception) {
                SyncLog.w(TAG, "Name repair failed for ${finding.protonId}: ${e.message}")
                failed++
            }
        }
        SyncLog.i(TAG, "Name repair for ${account.name}: $repaired repaired, $failed left alone")
        return Outcome(repaired, failed)
    }

    private fun unlock(account: Account) {
        SyncUtils.ensureKeysUnlocked(
            account, sessionManager::signedInSession, keyManager, apiClient, TAG
        )
    }

    /**
     * Whether the repair leaves contact [protonId] alone for its pinned keys and encryption settings (2.2.10, B-120):
     * [keyFieldCards] are the cards of Proton's copy that hold some, with their verdicts (ContactDecryptor.ReadCards). The
     * repair uploads Proton's whole copy signed with the primary user key, after which Proton Mail uses them without
     * asking. A phone edit leaves out those of a card that failed its check (the owner's "Leave those keys out") and waits
     * while one could not be checked (ContactCardSignature.keyFieldsUse, with the user keys alone counting:
     * SyncUtils.userKeysIncomplete); the repair does neither. It promises to take an
     * invented name off and leave everything else as it is, and the list it asked about names nothing else: leaving the
     * pins out would delete them from Proton without a word (they are Proton's copy, which Proton Mail offers to re-sign),
     * and carrying them would sign what no user key vouched for. So such a contact keeps its name and its warning, counted
     * among those left unchanged; an edit on the phone or in Proton's web takes the name off. Logged by the contact's id.
     */
    private fun leavesKeyFieldsAlone(
        accountName: String,
        protonId: String,
        keyFieldCards: List<Pair<Int, ContactCardSignature.Verdict>>,
    ): Boolean {
        val userKeysIncomplete = SyncUtils.userKeysIncomplete(accountName)
        val use = ContactCardSignature.keyFieldsUse(keyFieldCards.map { it.second }, userKeysIncomplete)
        if (use == ContactCardSignature.KeyFieldsUse.CARRY) return false
        SyncLog.w(
            TAG,
            "Name repair leaves contact=$protonId alone: the card holding its pinned keys and encryption settings " +
                (if (use == ContactCardSignature.KeyFieldsUse.WAIT) "could not be checked" else "failed the signature check") +
                ", and the repair changes the name only (B-120)"
        )
        return true
    }

    /** Proton's copy of a contact, parsed, with the cards that hold its KEY and X-PM-* and their verdicts (ContactDecryptor.readCards). */
    private class Copy(val vCard: VCard, val keyFieldCards: List<Pair<Int, ContactCardSignature.Verdict>>)

    private fun decode(accountName: String, protonId: String, cards: List<ContactCard>): Copy? = try {
        val read = contactDecryptor.readCards(accountName, protonId, cards)
        VCardText.read(read.vCard)?.let { Copy(it, read.keyFieldCards) }
    } catch (e: Exception) {
        SyncLog.d(TAG, "Name repair could not read a card: ${e.javaClass.simpleName}")
        null
    }

    /**
     * Every contact's cards, or an exception.
     *
     * A page that fails used to break the loop and return what had been collected so far, and the
     * scan then reported "no contact has a name Android invented" from a partial read: the most
     * reassuring answer the tool can give, produced by not having looked. Contacts the bulk export
     * skips are fetched one at a time, the same gap the backup builder covers, so a scan that
     * returns at all has really seen the whole account.
     */
    private suspend fun fetchAllCards(accountName: String, expected: Set<String>): Map<String, List<ContactCard>> {
        val byId = LinkedHashMap<String, List<ContactCard>>()
        var page = 0
        while (true) {
            coroutineContext.ensureActive()
            val response = try {
                apiClient.exportContacts(accountName, page, EXPORT_PAGE)
            } catch (e: Exception) {
                throw Incomplete("could not read your contacts (${e.javaClass.simpleName})")
            }
            if (!response.isSuccessful) throw Incomplete("Proton returned HTTP ${response.code()}${response.protonErrorSuffix(withError = false)}")
            val details = response.body()?.contacts ?: emptyList()
            details.forEach { byId[it.id] = it.cards }
            if (details.size < EXPORT_PAGE) break
            page++
        }
        val missed = expected.filter { it !in byId }
        for (id in missed) {
            coroutineContext.ensureActive()
            try {
                apiClient.getContact(accountName, id).body()?.contact?.let { byId[id] = it.cards }
            } catch (e: Exception) {
                throw Incomplete("contact $id could not be read (${e.javaClass.simpleName})")
            }
        }
        val stillMissing = expected.count { it !in byId }
        if (stillMissing > 0) throw Incomplete("$stillMissing contacts could not be read")
        return byId
    }

    /** Thrown rather than reporting a clean bill of health from a partial read. */
    class Incomplete(message: String) : Exception(message)

    private suspend fun allContactIds(accountName: String): Set<String> {
        val ids = LinkedHashSet<String>()
        var page = 0
        while (true) {
            coroutineContext.ensureActive()
            val response = apiClient.getContacts(accountName, page, HEADER_PAGE)
            if (!response.isSuccessful) throw Incomplete("Proton returned HTTP ${response.code()}${response.protonErrorSuffix(withError = false)}")
            val metas = response.body()?.contacts ?: emptyList()
            metas.forEach { ids.add(it.id) }
            if (metas.size < HEADER_PAGE) break
            page++
        }
        return ids
    }

    companion object {
        private const val TAG = "ContactNameRepair"
        private const val EXPORT_PAGE = 50
        private const val HEADER_PAGE = 100

        /**
         * The sync record [row] of a contact whose invented name the repair took off on Proton, which left it the display
         * name [fn] and no structured name. [before]: Proton's modify time of the copy the repair was built on; [after]:
         * that of the repair itself, from Proton's answer.
         *
         * A contact on the phone that held that copy takes [after] (ContactRecordTimes.afterOwnChange, 2.2.10): through 2.2.9
         * its record stayed at the time before, and a phone edit made before the next sync was held and asked about as a
         * change on both sides, though nothing but this repair had changed Proton's copy. Its rows on the phone still hold
         * the invented name, so it is marked to be fetched and written again ([STALE_NAME]): the next sync does that unless an
         * edit waits on the phone, whose upload leaves the invented name out itself and keeps the mark. One marked already for
         * a group of an older version (ContactGroupLinks.STALE_GROUPS) comes down by that mark, which stays. Any other record
         * keeps its time, which brings the contact down, or, off the phone, has a filter rule judge it again.
         */
        internal fun recordAfterRepair(row: ContactSyncEntity, fn: String?, before: Long, after: Long?): ContactSyncEntity {
            val repaired = row.copy(serverFn = fn, serverHasN = 0)
            val time = ContactRecordTimes.afterOwnChange(row.lastModified, before, after)
            if (row.androidRawContactId == null || time == null) return repaired
            return repaired.copy(
                lastModified = time,
                serverLabels = if (row.serverLabels == ContactGroupLinks.STALE_GROUPS) row.serverLabels else STALE_NAME
            )
        }

        /**
         * What ContactSyncEntity.serverLabels holds for a contact whose invented name the repair took off on Proton while the
         * phone's rows still hold it (2.2.10): no list of label ids, so the next sync finds other groups than recorded and
         * fetches and writes the contact, as for a contact marked ContactGroupLinks.STALE_GROUPS. A mark of its own (R10-REV-4):
         * that one also says that the phone's groups are out of step, and an edit made while the contact was fetched got
         * Proton's groups added, which undid an edit that took it out of one.
         */
        const val STALE_NAME = "!name"

            /**
             * Whether this card's structured name is Android's split of its own display name.
             *
             * Pure, and deliberately narrow: it fires only when the display name is an email
             * address and the given and family names put back together spell exactly that address.
             * A name somebody typed does not reassemble into their address, so it survives. A false
             * positive here would strip a real name off a real contact.
             */
            internal fun inventedName(protonId: String, vCard: VCard): Finding? {
            val fn = vCard.formattedName?.value?.trim().orEmpty()
            if (!fn.contains("@")) return null
            val n = vCard.structuredName ?: return null
            val given = n.given?.trim().orEmpty()
            val family = n.family?.trim().orEmpty()
            if (given.isEmpty() || family.isEmpty()) return null
            // Anything beyond a given and a family is not the provider's split of an address.
            val extras = n.additionalNames.orEmpty() + n.prefixes.orEmpty() + n.suffixes.orEmpty()
            if (extras.any { it.isNotBlank() }) return null
            val rebuiltWithDot = "$given.$family"
            val rebuiltWithSpace = "$given $family"
            val matches = rebuiltWithDot.equals(fn, ignoreCase = true) ||
                rebuiltWithSpace.equals(fn, ignoreCase = true)
            return if (matches) Finding(protonId, fn, given, family) else null
        }
    }
}
