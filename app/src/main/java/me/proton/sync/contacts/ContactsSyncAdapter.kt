package me.proton.sync.contacts

import android.accounts.Account
import android.accounts.AccountManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.*
import android.os.Bundle
import android.provider.ContactsContract
import me.proton.sync.FullResyncRecord
import me.proton.sync.FullResyncRuns
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncScheduling
import me.proton.sync.SyncTriggerType
import me.proton.sync.SyncUtils
import androidx.core.app.NotificationCompat
import ezvcard.VCard
import ezvcard.property.StructuredName
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.ProtonApiError
import me.proton.sync.api.ProtonRefusal
import me.proton.sync.api.UnauthorizedCodes
import me.proton.sync.api.exportContacts
import me.proton.sync.api.protonErrorSuffix
import me.proton.sync.api.models.*
import me.proton.sync.crypto.ContactCardSignature
import me.proton.sync.crypto.ContactDecryptor
import me.proton.sync.crypto.KeyManager
import me.proton.sync.db.daos.ContactSyncDao
import me.proton.sync.db.entities.ContactSyncEntity

/**
 * Two-way contacts sync adapter for Proton Contacts.
 *
 * ## Sync Flow (Remote → Local)
 * 1. **Fetch contact headers** — paginated list with ModifyTime for incremental detection
 * 2. **Bulk export** — GET contacts/v4/export (50 per page) with fallback to individual GET
 * 3. **Decrypt & map** — ContactDecryptor merges card types 0/1/2/3 → ContactsMapper
 * 4. **Group sync** — Proton labels (Type=2) → Android ContactsContract.Groups
 * 5. **Orphan cleanup** — remove local contacts with no server mapping
 *
 * ## Sync Flow (Local → Remote)
 * 6. **Detect dirty contacts** — DIRTY=1 in ContactsContract
 * 7. **Build vCard** — ContactDecryptor.encryptContactCards() splits into Type 0/2/3
 * 8. **Batch upload** — max 10 contacts per createContacts API call
 * 9. **Conflict resolution** — notification with local/remote/skip options
 *
 * ## Card Type Split (as Proton's web client splits a contact)
 * - Type 0 (cleartext): VERSION, PRODID, CATEGORIES (only when groups exist)
 * - Type 2 (signed): FN, EMAIL, UID, KEY, X-PM-* crypto preferences
 * - Type 3 (encrypted+signed): N, TEL, ADR, BDAY, ORG, NOTE, PHOTO, etc.
 *
 * @see ContactDecryptor for card encryption/decryption and type splitting
 * @see ContactsMapper for vCard → Android ContactsContract mapping
 */
class ContactsSyncAdapter(
    context: Context,
    autoInitialize: Boolean,
    private val apiClient: ProtonApiClient,
    private val sessionManager: AccountSessionManager,
    private val contactDecryptor: ContactDecryptor,
    private val contactSyncDao: ContactSyncDao,
    private val keyManager: KeyManager
) : AbstractThreadedSyncAdapter(context, autoInitialize, false) {

    companion object {
        /** [downloadTargetFor]: insert a new raw contact rather than write into a mapped one. */
        private const val NEW_ROW = -1L



        /**
         * What to store for a name part, so the backfill can tell "not looked at" from "looked at,
         * and there was nothing there".
         *
         * Null means unknown and keeps the backfill trigger armed. A card can carry an N with
         * neither a given nor a family, holding only a prefix or a suffix, and storing null for
         * both then left the trigger permanently true: every sync re-fetched and re-decrypted
         * those contacts for ever without being able to record anything that would stop it.
         * An empty string says the card was read and the part was absent.
         */
        internal fun recordedNamePart(vCard: VCard, value: String?): String? = when {
            value != null -> value
            vCard.structuredName != null -> ""
            else -> null
        }

        /**
         * Proton's display name when the phone's is only Android's shortening of it, else null.
         *
         * Split out from [preserveServerDisplayName] so the decision can be exercised directly;
         * every condition here exists to keep a name somebody typed from being reverted.
         */
        internal fun serverDisplayNameToRestore(
            serverHasN: Int?,
            serverFn: String?,
            serverGiven: String?,
            serverFamily: String?,
            localFn: String?,
            given: String?,
            family: String?,
            extraParts: List<String>,
        ): String? {
            // Contacts Proton has no structured name for belong to stripInventedName.
            if (serverHasN != 1) return null
            val server = serverFn?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val local = localFn?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (local == server) return null
            // The provider does not always derive the display name from the parts: given a name it
            // cannot parse it keeps the whole string and re-spaces the punctuation, so
            // "Jana.beispiel@example.org" comes back as
            // "Jana beispiel@example. org" while given and family stay untouched. Folded
            // to letters and digits the two are identical, and identical letters in identical order
            // is not something a person edits a name into. Proton's punctuation wins.
            // Case is PRESERVED in this comparison. The provider re-spaces punctuation; it never
            // changes a letter's case. So folding case away meant a correction that fixed the
            // capitalisation AND happened to sit on a name the provider had re-spaced looked like
            // pure punctuation and was reverted forever. Respecting case makes the two causes
            // distinguishable, and makes the extra "differs by more than case" clause that used to
            // sit here unnecessary.
            if (foldPreservingCase(local) == foldPreservingCase(server)) {
                return serverFn
            }
            // Null on rows written before the columns existed. Not knowing what Proton held is a
            // reason to send what the phone has, not to overwrite it with a guess.
            if (serverGiven == null && serverFamily == null) return null

            val g = given.orEmpty().trim()
            val f = family.orEmpty().trim()
            if (g != serverGiven.orEmpty().trim()) return null
            if (f != serverFamily.orEmpty().trim()) return null
            // A title or suffix the user typed is real content Proton's FN does not have, so the
            // card goes up as it is rather than reverting to a name predating the addition.
            if (extraParts.any { it.isNotBlank() }) return null
            // The clincher: the display name is exactly what Android builds from the two parts.
            // Anything else means somebody typed it, and a typed name is never overwritten.
            val derived = listOf(g, f).filter { it.isNotEmpty() }.joinToString(" ")
            if (local != derived) return null
            // Proton's name as recorded, byte for byte: compared trimmed above, never restored trimmed (2.2.10).
            return serverFn
        }

        /**
         * Whether a display name on a Proton contact with NO structured name is Android's own
         * doing, rather than something a person typed.
         *
         * Pulled out of [stripInventedName] and made internal for the same reason
         * [serverDisplayNameToRestore] is: the two are siblings deciding the same question for the
         * two halves of the address book, and the last time only one of them was fixed, the bug the
         * fix was written for stayed live on the other half for a whole release. A sibling that
         * cannot be tested is how that happens twice.
         *
         * @param rebuilt given and family rejoined with a single space, which is what the provider
         *   composes a display name from.
         */
        internal fun isAndroidsOwnDerivation(
            localFn: String,
            serverFn: String,
            rebuilt: String,
        ): Boolean = localFn == serverFn ||
            // Case preserved, exactly as in the sibling: the provider re-spaces punctuation and
            // never touches case, so a difference in case is somebody typing. Folding it away made
            // a user fixing "jane doe" to "Jane Doe" look like a derivation, and the
            // correction was deleted and the lower-case name put back on every sync.
            (rebuilt.isNotEmpty() && foldPreservingCase(rebuilt) == foldPreservingCase(serverFn))

        /** Letters and digits only, single-spaced: how the provider's split mangles punctuation. */
        internal fun foldPreservingCase(value: String): String =
            value.map { if (it.isLetterOrDigit()) it else ' ' }
                .joinToString("")
                .split(' ')
                .filter { it.isNotEmpty() }
                .joinToString(" ")

        /** As above, and case-blind. Kept for callers that genuinely want to ignore case. */
        internal fun foldForComparison(value: String): String = foldPreservingCase(value).lowercase()

        /**
         * The display names (FN) an upload sends, in order, as indexes into Proton's [serverFns], -1 for the phone's
         * own; null when Proton has none, or one the phone's is not, or the phone has none, so the phone's one FN goes up
         * as always (B-100). Proton keeps several FN and shows the first by PREF; the phone holds one. That one stands for
         * the FN the last download recorded ([recordedServerFn]), or, without a record still on Proton's card, the one
         * equal to the phone's, else Proton's first. Not renamed (the phone's equals it, whitespace at either end aside):
         * Proton's order is kept, Proton's own name in the phone's place, so a record made before this fix (the merge then
         * kept Proton's least preferred FN) changes nothing on Proton, and the name goes up byte for byte as Proton has it
         * (2.2.10, found on a device: one ending in a no-break space lost it, which Kotlin's trim() takes, as the merge
         * did). The same for Proton's only name. Renamed: the phone's goes first and Proton's others follow, without one
         * equal to the phone's.
         */
        internal fun displayNameOrder(serverFns: List<String?>, phoneFn: String?, recordedServerFn: String?): List<Int>? {
            if (serverFns.isEmpty()) return null
            val phone = phoneFn?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val names = serverFns.map { it?.trim().orEmpty() }
            if (names.size == 1) return if (names[0] == phone) listOf(0) else null
            val recorded = recordedServerFn?.trim()
            val owned = names.indexOfFirst { recorded != null && it == recorded }.takeIf { it >= 0 }
                ?: names.indexOf(phone).takeIf { it >= 0 } ?: 0
            val others = names.indices.filter { it != owned && names[it].isNotEmpty() && names[it] != phone }
            return if (names[owned] == phone) {
                names.indices.filter { it == owned || it in others }
            } else {
                listOf(-1) + others
            }
        }

        /**
         * [vCard], an upload built from the phone's rows, given the display names it sends (B-100): in [displayNameOrder]'s
         * order of Proton's [serverFns] and the phone's own, Proton's text for each name the phone did not rename, byte for
         * byte (2.2.10, found on a device: one ending in a no-break space went up without it), numbered PREF 1..n when
         * there are several, as web numbers FN before every save (surgery.ts prepareForSaving); one goes up without PREF,
         * as always. Proton keeps several FN per contact and web shows the first by PREF as the name, the rest under
         * "Other names" (WebClients vcardProperties.ts fn '1*', ContactSummary.tsx); the phone holds one and FN is managed,
         * so through 2.2.7 a phone-side edit deleted the others on Proton. Changes nothing where the order is null. The
         * number of Proton's other names it put on the upload. Pure.
         */
        internal fun applyDisplayNameOrder(
            vCard: VCard,
            serverFns: List<ezvcard.property.FormattedName>,
            recordedServerFn: String?,
        ): Int {
            val own = vCard.formattedName ?: return 0
            val order = displayNameOrder(serverFns.map { it.value }, own.value, recordedServerFn) ?: return 0
            val fns = order.map { if (it < 0) own else serverFns[it] }
            if (fns.size < 2) {
                // One name: Proton's own where the phone did not rename it, its language and label too (2.2.11), without PREF.
                val only = fns.single().takeIf { it !== own } ?: return 0
                vCard.removeProperties(ezvcard.property.FormattedName::class.java)
                vCard.addFormattedName(ezvcard.property.FormattedName(only).apply { pref = null })
                return 0
            }
            vCard.removeProperties(ezvcard.property.FormattedName::class.java)
            fns.forEachIndexed { i, fn ->
                fn.pref = i + 1
                vCard.addFormattedName(fn)
            }
            return fns.size - 1
        }

        /**
         * Proton's phone numbers an upload keeps although the phone copy lacks them (B-100): those Proton holds as a tel:
         * URI (no text) that are not on the card yet, as many as the phone copy has phone rows without a number. Through
         * 2.2.7 such a number came down as an empty row, which the upload leaves out (TEL is the phone's to write), so an
         * edit of the contact deleted the number on Proton. LegacyPhoneCopies fills such rows in, from the same numbers in
         * the same order; until it has, this keeps them on Proton.
         */
        internal fun unreadNumbersToCarry(
            serverTels: List<ezvcard.property.Telephone>,
            cardNumbers: Set<String>,
            emptyRows: Int,
        ): List<ezvcard.property.Telephone> {
            if (emptyRows <= 0) return emptyList()
            return serverTels.filter { it.text == null && it.uri != null }
                .filter { ContactsMapper.phoneNumberOf(it)?.let { n -> n !in cardNumbers } == true }
                .take(emptyRows)
        }

        /** A contact's Proton groups as [ContactSyncEntity.serverLabels] records them: label ids sorted, comma-joined (B-110). */
        internal fun labelKey(labelIds: List<String>?): String = labelIds.orEmpty().sorted().joinToString(",")

        /**
         * The groups to record for a contact Proton just took from the phone (ContactSyncEntity.serverLabels; 2.2.10,
         * R10B-REV-1), as Proton's [answer] lists them: the Contact in it is the one of the contact list, LabelIDs included
         * (WebClients interfaces/contacts/Contact.ts ContactMetadata, go-proton-api contact_types.go). Through 2.2.9 an
         * upload recorded none, so the next sync took the groups Proton listed by then for the phone's ([groupDrift]): a
         * contact put into a group in Proton web between its upload and that sync never got there on the phone, and the phone's
         * next edit took it out of the group again.
         *
         * Null, the record it left before, where the answer lists other groups than [named] says the upload put the contact
         * in: Proton did not take one of them, or gave the groups from before the upload, which the next sync would take for a
         * change and download the contact for.
         */
        internal fun labelsAfterUpload(answer: Map<*, *>?, named: (Set<String>) -> Boolean): String? {
            val listed = (answer?.get("Contact") as? Map<*, *>)?.get("LabelIDs") as? List<*> ?: return null
            return listed.filterIsInstance<String>().toSet().takeIf(named)?.let { labelKey(it.toList()) }
        }

        /**
         * Ties each group of [vCard]'s CATEGORIES that Proton has only some of the contact's addresses in ([addressLabels]: each
         * address with its label ids; [labelNames]: the labels' ids by name) to those addresses, by their vCard group
         * (item1.CATEGORIES beside item1.EMAIL), as Proton web writes and reads it (2.2.11, B-125). Proton web gives groups to
         * addresses, the phone to contacts: untied, any edit on the phone put every address of the contact into the group. The
         * contact as a whole stays in a group all its addresses are in, one only the phone has, and one whose addresses are gone
         * from the phone without another in their place. Pure.
         */
        internal fun tieGroups(vCard: VCard, addressLabels: List<Pair<String, Set<String>>>, labelNames: Map<String, String>) {
            fun plain(address: String?) = address?.trim()?.lowercase().orEmpty()
            val whole = mutableListOf<String>()
            val tied = LinkedHashMap<String, MutableList<String>>()
            for (name in vCard.categories?.values.orEmpty().distinct()) {
                val id = labelNames[name]
                val on = addressLabels.filter { id != null && id in it.second }.map { plain(it.first) }.toSet()
                val mine = vCard.emails.filter { plain(it.value) in on }
                // Its address corrected on the phone: the one Proton does not have yet took its place.
                val there = addressLabels.map { plain(it.first) }.toSet()
                val holders = mine.ifEmpty { if (on.isEmpty()) emptyList() else vCard.emails.filter { plain(it.value) !in there } }
                if (addressLabels.all { plain(it.first) in on } || holders.isEmpty() || mine.any { it.group.isNullOrEmpty() }) whole += name
                else holders.forEach { email ->
                    if (email.group.isNullOrEmpty()) email.group = freeGroup(vCard)
                    tied.getOrPut(email.group) { mutableListOf() } += name
                }
            }
            if (tied.isEmpty()) return
            vCard.removeProperties(ezvcard.property.Categories::class.java)
            if (whole.isNotEmpty()) vCard.addCategories(ezvcard.property.Categories().apply { values.addAll(whole) })
            for ((group, names) in tied) vCard.addCategories(ezvcard.property.Categories().apply { values.addAll(names) }.also { it.group = group })
        }

        /** The lowest item<N> no property of [vCard] has, as ContactDecryptor.addItemGroups gives one. */
        private fun freeGroup(vCard: VCard): String {
            val taken = vCard.properties.mapNotNullTo(HashSet()) { it.group?.lowercase() }
            return generateSequence(1) { it + 1 }.map { "item$it" }.first { it !in taken }
        }

        /** What a sync does about a contact's groups (B-110; [groupDrift]). */
        internal enum class GroupDrift { NONE, ADOPT, FETCH, MERGE }

        /**
         * [headerKey] is the contact's groups as Proton lists them now, [recorded] as at the phone's last take of Proton's
         * copy. No record: take the header's without a fetch. Different and no unsent edit on the phone: fetch.
         * With one: web's change goes into the phone's rows, which its upload then sends (2.2.11, B-125; [takeWebsGroups]). Through
         * 2.2.10 that upload sent the groups from before it, and so undid what was done in Proton web. Not while the record is a
         * mark, which says nothing of the groups.
         */
        internal fun groupDrift(headerKey: String, recorded: String?, edited: Boolean): GroupDrift = when {
            recorded == null -> GroupDrift.ADOPT
            recorded != headerKey && !edited -> GroupDrift.FETCH
            recorded != headerKey && recorded != ContactGroupLinks.STALE_GROUPS && recorded != ContactNameRepair.STALE_NAME -> GroupDrift.MERGE
            else -> GroupDrift.NONE
        }

        /**
         * The display name a path that records Proton's card without rewriting the phone keeps on record (B-100): the
         * recorded one while it is still one of the card's names ([cardFns]), as the phone still shows it, else the
         * card's first. Since 2.2.8 the merge puts Proton's preferred name first, while a phone written through 2.2.7
         * shows the least preferred; moving the record without the phone made the next upload read the phone's name as
         * a rename and drop Proton's preferred one. Only a path that writes the phone records the first name. Whitespace
         * is no difference ([sameButSpaces]).
         */
        internal fun recordedDisplayName(recorded: String?, cardFns: List<String?>): String? =
            recorded?.takeIf { r -> cardFns.any { sameButSpaces(it, r) } } ?: cardFns.firstOrNull()

        /**
         * Whether Proton's [name] is the [recorded] one but for whitespace. Versions up to 2.2.9 read a name folded after a space
         * without that space, and recorded and showed it so (LegacyPhoneCopies). Such a record stays until the contact's rows are
         * made whole, and becomes whole with them (2.2.10, with R11-LOOK-CUT-RECORD): with the name whole in the record alone, as a
         * contact rule left it that was judged again while an edit waited, that edit's upload took the phone's name for one the
         * user typed, and sent Proton a first and last name nobody had entered.
         */
        private fun sameButSpaces(name: String?, recorded: String?): Boolean =
            name != null && name.filterNot { it.isWhitespace() } == recorded?.filterNot { it.isWhitespace() }

        /**
         * The sync record of a contact with the names of Proton's card [vCard], for a path that leaves the phone's rows as they
         * are: the display name by [recordedDisplayName], the first and last name as recorded while Proton's are the same
         * ([sameButSpaces]).
         */
        internal fun ContactSyncEntity.withNamesOf(vCard: VCard): ContactSyncEntity {
            fun part(recorded: String?, name: String?) = recordedNamePart(vCard, name).let { if (sameButSpaces(it, recorded)) recorded else it }
            return copy(
                serverFn = recordedDisplayName(serverFn, vCard.formattedNames.map { it.value }),
                serverHasN = if (hasStructuredName(vCard)) 1 else 0,
                serverGiven = part(serverGiven, vCard.structuredName?.given),
                serverFamily = part(serverFamily, vCard.structuredName?.family),
            )
        }

        /**
         * Whether the card carries a real structured name, as opposed to none at all.
         *
         * Blank-aware on purpose: `buildVCardFromAndroid` adds empty strings for the middle name,
         * prefix and suffix unconditionally, so a null check would call almost every uploaded card
         * named and defeat the whole point of recording this.
         */
        internal fun hasStructuredName(vCard: VCard): Boolean {
            val n = vCard.structuredName ?: return false
            val parts = listOfNotNull(n.given, n.family) +
                n.additionalNames.orEmpty() + n.prefixes.orEmpty() + n.suffixes.orEmpty()
            return parts.any { it.isNotBlank() }
        }

        /**
         * The vCard group each of an upload's addresses ([phone], the phone's, in order) takes from Proton's copy
         * ([server]: each address with its group), null for one that takes none: Proton's grouped addresses of one value
         * (compared without case and the whitespace at either end) give their groups to the phone's of that value in
         * order, each group to one address. Until the seventh review of 2.2.10 (as R7C-FIELDFORMS-MATCH found for the
         * types) the last of Proton's groups for a value went to every phone address of it, so of an address Proton holds
         * twice, both took the second's group, the repeat lost it ([withoutGroupCollisions]), and the first's pinned key
         * and encryption settings were dropped as those of an address gone. Pure.
         */
        internal fun addressGroups(phone: List<String?>, server: List<Pair<String?, String?>>): List<String?> {
            val left = HashMap<String, MutableList<String>>()
            for ((address, group) in server) {
                if (group.isNullOrEmpty() || address.isNullOrBlank()) continue
                left.getOrPut(address.trim().lowercase()) { mutableListOf() }.add(group)
            }
            return phone.map { address -> address?.trim()?.lowercase()?.let { left[it]?.removeFirstOrNull() } }
        }

        /**
         * The addresses' vCard groups with every case-blind repeat cleared (null), so the upload gives that address a
         * group of its own (ContactDecryptor.addItemGroups). Proton web reads groups in lower case and ties pinned keys
         * and encryption settings to an address by its group, so through 2.2.7 an address added on the phone (ITEM1)
         * next to web's item1 shared that address's settings in web; Proton stored both as they were (B-100). Of such
         * a pair the lower-case one keeps its group, as web wrote it, else the first.
         */
        internal fun withoutGroupCollisions(groups: List<String?>): List<String?> {
            val keeper = HashMap<String, Int>()
            groups.forEachIndexed { i, g ->
                if (g.isNullOrEmpty()) return@forEachIndexed
                val key = g.lowercase()
                val current = keeper[key]
                if (current == null || (groups[current] != key && g == key)) keeper[key] = i
            }
            return groups.mapIndexed { i, g -> if (g.isNullOrEmpty() || keeper[g.lowercase()] == i) g else null }
        }

        private const val TAG = "ContactsSync"
        private const val PAGE_SIZE = 100
        private const val PARALLEL_FETCHES = 5

        /** How many contacts [fillEmptyNumbers] reads from Proton in one run, and those it tried in this process. */
        private const val MAX_FILLED_PER_RUN = 20
        private val emptyNumbersTried: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /**
         * Samsung's ContactsProvider flips DIRTY=1 on rows we insert even through the
         * sync-adapter URI, and the resulting change notification makes the framework
         * auto-queue one more sync right after ours finishes (~60-90ms later in the field).
         * That follow-up re-fetches every contact header from Proton and finds nothing to do.
         *
         * Remember when each account last finished successfully, plus a fingerprint of the
         * local state that sync would have pushed, so a non-manual sync arriving inside this
         * window against unchanged local state can be skipped. Both are in-memory on purpose:
         * the echo always lands in the same process, and after a restart the debounce simply
         * does not apply, which is the safe direction to fail.
         */
        private const val FOLLOW_UP_SYNC_WINDOW_MS = 30_000L
        private val lastCompletedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private val lastUploadSignature = java.util.concurrent.ConcurrentHashMap<String, String>()

        // Proton's system label names, which a contact group may not take (WebClients
        // FORBIDDEN_LABEL_NAMES). Internal rather than private so the filter preview screens out
        // the same system groups the upload path does; two copies of this list would eventually
        // disagree about whether "Starred" is a group a rule can match.
        internal val FORBIDDEN_GROUP_NAMES = setOf(
            "inbox", "drafts", "sent", "starred", "archive", "spam", "trash", "outbox"
        )
    }

    /** Android could not open the contacts for this sync: no permission. */
    override fun onSecurityException(account: Account, extras: Bundle, authority: String, syncResult: SyncResult) =
        me.proton.sync.SyncPermissions.endsRun(
            context, account,
            // Caught: thrown here it would end the app.
            try { AccountManager.get(context).getUserData(account, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME) } catch (e: SecurityException) { null } ?: account.name,
            authority, me.proton.sync.SyncPermissions.CONTACTS, extras, syncResult, TAG
        )

    override fun onPerformSync(
        account: Account,
        extras: Bundle,
        authority: String,
        provider: ContentProviderClient,
        syncResult: SyncResult
    ) {
        if (me.proton.sync.recovery.DataRecovery.endsSync(context, account, authority, extras, syncResult)) return // the app's data does not open (2.2.10)
        // Off means off, wherever the request came from, and BEFORE the ongoing notification or
        // any result is recorded. requestSync ignores setSyncAutomatically and a dozen places ask
        // for a sync, so the adapter is the only place this can be settled once. It sits here
        // rather than inside the sync itself because returning from there left err == null, and
        // savePostSyncResult then wrote a lastSync timestamp and cleared the failure notice for a
        // sync that never ran: the status banner would claim everything was up to date, above two
        // counts of zero.
        if (!ContentResolver.getSyncAutomatically(account, SyncConstants.AUTHORITY_CONTACTS)) {
            SyncLog.i(TAG, "Contact sync is switched off for ${account.name}; not syncing")
            return
        }

        // Resolve parent account up front so the ongoing-progress notification groups
        // contacts + calendar under one logical account regardless of which adapter
        // started first. Falls back to the address-book account name if no parent.
        val parentForNotif = AccountManager.get(context)
            .getUserData(account, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME) ?: account.name
        // Android's retry of a manual sync the retry rule no longer allows, or a manual background request an older
        // version left queued: ended here, before the ongoing notification, with no result, so nothing retries it.
        if (SyncScheduling.endsStaleManualRun(context, parentForNotif, extras, "Contacts", TAG)) return
        // On Manual only, a sync Android started by itself (its automatic sync or this type's switch turned on): ended
        // the same way. The app's own requests, and Android's upload after an edit, go on.
        if (SyncScheduling.endsUnaskedRun(context, parentForNotif, extras, "Contacts", TAG)) return
        SyncNotificationHelper.showOngoing(context, parentForNotif, "contacts")
        try {
            SyncUtils.withSyncLock("contacts", account.name, TAG) {
                doPerformSync(account, extras, authority, provider, syncResult)
            }
        } finally {
            SyncNotificationHelper.clearOngoing(context, parentForNotif, "contacts")
        }
    }

    private fun doPerformSync(
        account: Account,
        extras: Bundle,
        authority: String,
        provider: ContentProviderClient,
        syncResult: SyncResult
    ) {
        // A human verification Proton asks for from now on, the preflight's requests included, is this run's
        // (SyncUtils.savePostSyncResult).
        val syncStartedMs = System.currentTimeMillis()
        // The sync adapter receives the address book account, but the API session
        // is stored on the main account. Look up the parent account.
        val parentAccountName = AccountManager.get(context).getUserData(account, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME)
            ?: account.name
        val parentAccount = Account(parentAccountName, ProtonSyncApp.ACCOUNT_TYPE)
        val triggerType = SyncTriggerType.fromExtras(extras)
        SyncLog.i(TAG, "Starting contacts sync for ${account.name} (${triggerType.label})")

        val isManual = extras.getBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, false)
        val syncSessionUid = when (val pf = SyncUtils.runSyncPreflight(
            context = context,
            parentAccount = parentAccount,
            sessionManager = sessionManager,
            keyManager = keyManager,
            apiClient = apiClient,
            isManual = isManual,
            syncResult = syncResult,
            syncTypeLabel = "Contacts",
            tag = TAG
        )) {
            is SyncUtils.PreflightResult.Abort -> return
            is SyncUtils.PreflightResult.Proceed -> pf.session.uid
        }

        if (!isManual && isRedundantFollowUp(account, provider)) return
        // The full re-sync record this run starts under (B-092, 2.2.10): a clean run ends it (SyncUtils.savePostSyncResult).
        // A forced run keeps a verification failure a soft error, so Android's retry finishes the re-sync, only while it is
        // open: a late retry of a re-sync whose job is done fails like any run.
        val resyncAtStart = FullResyncRuns.idAtStart(context, parentAccountName, FullResyncRecord.TYPE_CONTACTS, TAG)
        val forcedResync = if (resyncAtStart != null) SyncUtils.forcedResyncOf(extras) else null
        // The address book's row in the Contacts provider's Settings when the provider holds none yet (B-108): written
        // before this sync's first contact makes the provider create one with "All other contacts" off (contacts
        // permission missing when the account was added, Contacts Storage cleared). A row that exists stays.
        me.proton.sync.backup.AccountProvisioner.ensureContactsSettings(context, account, created = false)

        // Run sync uninterruptibly — framework thread interrupts must not cancel API calls
        val err = SyncUtils.runUninterruptible {
            performContactsSync(account, parentAccountName, provider, syncResult)
            // Once per account, after the whole sync and its upload: the encrypted cards versions up to 2.2.7 signed over
            // another text (B-100). Here rather than in performContactsSync, which it would grow (the ART limits).
            resignLegacyCards(account, parentAccountName, provider, syncResult, syncSessionUid)
        }
        // The run's notes, Proton's contact list among them, go with it: the next one has none until its own header pass.
        val notes = runNotes
        runNotes = null

        if (err == null) {
            val key = "${account.type}:${account.name}"
            // Snapshot first: an unreadable signature must leave no stale entry behind, or the
            // next echo would compare against a fingerprint from an older run.
            // Nor may one that holds an edit made while this run worked: the next sync is that edit's (2.2.10, the notes).
            val signature = localUploadSignature(account, provider, notes)
            if (signature != null) lastUploadSignature[key] = signature else lastUploadSignature.remove(key)
            lastCompletedAt[key] = System.currentTimeMillis()
        }

        SyncUtils.savePostSyncResult(
            context = context,
            parentAccountName = parentAccountName,
            syncType = "contacts",
            syncTypeLabel = "Contacts",
            err = err,
            syncResult = syncResult,
            tag = TAG,
            syncStartedMs = syncStartedMs,
            forcedResync = forcedResync,
            sessionStillCurrent = sessionManager.isAccountsSession(parentAccountName, syncSessionUid),
            resyncRecordId = resyncAtStart,
        )
        if (err == null && !syncResult.hasError()) askForSyncOfEditDuringRun(account, parentAccountName, provider, extras, notes)
    }

    /**
     * After a clean run Android started for an edit on the phone, which leaves an edit made while it ran ([notes],
     * ContactsRunNotes.leavesEdit, and leavesGroupChange for a group renamed or deleted meanwhile): that edit's own sync is asked for here, as the calendar's is since 2.2.10 (2.2.11, B-125).
     * Android dropped its request as the running sync's double, so the edit waited for the next scheduled sync, on Manual only
     * for the user's. At most one per such run, as the sync asked for here is not Android's own. Never fails the sync.
     */
    private fun askForSyncOfEditDuringRun(
        account: Account, parentAccountName: String, provider: ContentProviderClient, extras: Bundle, notes: ContactsRunNotes?
    ) {
        try {
            if (notes == null || !SyncScheduling.isAndroidsUploadSync(extras)) return
            val leaves = notes.leavesEdit(dirtyRows(account, provider) ?: return, PhoneCopyStore(provider, account)::changedSince) ||
                notes.leavesGroupChange(ContactGroupRows.read(provider, account))
            if (!leaves) return
            SyncScheduling.requestSyncForEditDuringRun(context, account, SyncConstants.AUTHORITY_CONTACTS, parentAccountName)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Whether a contact edited on the phone is left after this sync could not be read, or its sync not asked for (${e.javaClass.simpleName})")
        }
    }

    /** The raw contacts of [account] marked as edited, by id; null when they cannot be read. */
    private fun dirtyRows(account: Account, provider: ContentProviderClient): List<Long>? {
        val ids = ArrayList<Long>()
        provider.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(ContactsContract.RawContacts._ID),
            "${ContactsContract.RawContacts.DIRTY} = 1 AND " +
                "${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND " +
                "${ContactsContract.RawContacts.ACCOUNT_TYPE} = ?",
            arrayOf(account.name, account.type),
            "${ContactsContract.RawContacts._ID} ASC"
        )?.use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) } ?: return null
        return ids
    }

    /**
     * True when this looks like the provider's own echo of the sync we just finished:
     * scheduled (not user-requested), landed inside [FOLLOW_UP_SYNC_WINDOW_MS] of a successful
     * run, and the local state that sync would push is byte-for-byte what it was when that run
     * ended. Skipping it saves a full contact-header fetch per sync on devices whose provider
     * re-dirties sync-adapter writes.
     *
     * Anything the user actually asked for always runs, as does anything whose local state moved.
     */
    private fun isRedundantFollowUp(account: Account, provider: ContentProviderClient): Boolean {
        val key = "${account.type}:${account.name}"
        val last = lastCompletedAt[key] ?: return false
        val sinceMs = System.currentTimeMillis() - last
        if (sinceMs !in 0 until FOLLOW_UP_SYNC_WINDOW_MS) return false

        val previous = lastUploadSignature[key] ?: return false
        // Fail open: if the state cannot be read, run the sync rather than risk dropping changes.
        val current = localUploadSignature(account, provider) ?: return false
        if (current != previous) {
            SyncLog.d(TAG, "Local state changed since the last sync, not skipping. was=[$previous] now=[$current]")
            return false
        }

        SyncLog.i(TAG, "Skipping scheduled sync ${sinceMs}ms after the last one (no local changes pending)")
        return true
    }

    /**
     * Fingerprint of everything in the provider a sync would push upward. Null if it cannot be
     * read, which callers must treat as "run the sync".
     *
     * Null too, with the [notes] of a run that is over, while the phone holds an edit made during that run which it did not
     * deal with (ContactsRunNotes.leavesEdit, 2.2.10): Android asks for that edit's sync about half a minute after it, and
     * through 2.2.9 a run that ended in between had signed the edit off as its own, so that sync was taken for the
     * provider's echo and the edit waited for the next scheduled one, or on Manual only for the user's. A contact the run
     * tried to send and left dirty may hold such an edit too, a refused one the user corrected say, which only its rows tell.
     *
     * Compares as a *set*, not a count, because both halves have a trap:
     *
     * - Dirty raw contacts: [uploadDirtyContacts] deliberately leaves DIRTY=1 on rows the user
     *   answered "Skip" for, and that decision is persisted, so a count would stay non-zero
     *   forever and silently disable the debounce for the account. The same row staying dirty
     *   leaves the signature unchanged, which is the behaviour we want.
     * - Group titles: deleting or renaming a group sets DIRTY on no raw contact at all (see
     *   syncContactLabels), so group work is invisible to the dirty set and needs its own
     *   channel. Live titles rather than tombstones: a tombstone stays until a sync sends its
     *   deletion, and through 2.2.9 none was ever removed.
     */
    private fun localUploadSignature(account: Account, provider: ContentProviderClient, notes: ContactsRunNotes? = null): String? {
        return try {
            val dirtyIds = dirtyRows(account, provider) ?: return null
            if (notes?.leavesEdit(dirtyIds, PhoneCopyStore(provider, account)::changedSince) == true) {
                SyncLog.i(TAG, "A contact was edited on the phone while this sync ran; the next sync is not taken for an echo of this one")
                return null
            }

            // Its new title or its deletion is no part of this run either.
            if (notes?.leavesGroupChange(ContactGroupRows.read(provider, account)) == true) return null

            val titles = sortedSetOf<String>()
            provider.query(
                ContactsContract.Groups.CONTENT_URI,
                arrayOf(ContactsContract.Groups.TITLE),
                "${ContactsContract.Groups.DELETED} = 0 AND " +
                    "${ContactsContract.Groups.ACCOUNT_NAME} = ? AND " +
                    "${ContactsContract.Groups.ACCOUNT_TYPE} = ?",
                arrayOf(account.name, account.type),
                null
            )?.use { c ->
                while (c.moveToNext()) c.getString(0)?.let { titles.add(it) }
            } ?: return null

            "${dirtyIds.joinToString(",")}|${titles.joinToString(",")}"
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read local state, running sync anyway: ${e.message}")
            null
        }
    }

    private suspend fun performContactsSync(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult
    ) {
        // Fetch Proton contact labels/groups and sync to Android groups. An open Remote-to-Local full re-sync takes Proton's
        // side for a group deleted or renamed on the phone before the press too (B-111, B-092).
        val contactLabels = syncContactLabels(parentAccountName, account, provider)

        // Contact filter. Verdicts are acted on: contacts the rules exclude are not downloaded or
        // uploaded, and removing excluded ones already on the phone waits for the user's
        // confirmation. When no rules are configured it runs the built-in presets as a log-only
        // probe, so a single verbose sync can report how much of this account looks auto-created
        // by Proton.
        rejudgeExclusionsAfterNumberFix(parentAccountName)
        rejudgeExclusionsAfterAddressFix(parentAccountName)
        val filterSession = me.proton.sync.contacts.filter.ContactFilterSession.create(
            context = context,
            accountName = parentAccountName,
            labelIdToName = contactLabels.names,
            labelsUsable = contactLabels.fetched,
        )

        // Where a display name goes when Proton has no first or last name for the contact.
        val nameMode = ContactNameMode.of(context, parentAccountName)
        // Set when the user changes that setting. Contacts already on the phone are otherwise
        // skipped as unchanged, so the new setting would silently do nothing to them.
        val nameModeReapply = ContactNameMode.needsReapply(context, parentAccountName)
        if (nameModeReapply) {
            SyncLog.i(TAG, "Contact name mode is now $nameMode for $parentAccountName; re-applying it to existing contacts")
        }
        // The contacts an earlier pass of the re-apply did not reach (B-113, 2.2.10), fetched again until written with it.
        val nameModeOwed = ContactNameReapply.owed(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName
        )

        // Fetch all contacts from Proton (paginated)
        val allContacts = fetchAllContacts(parentAccountName)
        if (allContacts == null) {
            syncResult.stats.numIoExceptions++
            SyncUtils.recordSwallowedFailure("contacts", parentAccountName, "Failed to fetch contacts from server")
            return
        }
        SyncLog.i(TAG, "Fetched ${allContacts.size} contact headers from Proton for $parentAccountName")
        // Not without the groups while the contacts come down again after a start-over (2.2.10): ended like one whose contact list
        // could not be read. After that list, which names the reason where the connection, Proton or the session is why.
        if (StartOverContacts.waitsForGroups(context, parentAccountName, contactLabels.fetched) { allContacts.any { !it.labelIds.isNullOrEmpty() } }) {
            SyncLog.w(TAG, "Proton's contact groups could not be read, so the contacts of $parentAccountName wait for the next sync: they would come down without them")
            syncResult.stats.numIoExceptions++
            SyncUtils.recordSwallowedFailure("contacts", parentAccountName, "Failed to fetch contacts from server")
            return
        }

        // Groups whose label Proton no longer has leave the phone, once this listing confirms it (B-111), and so do the
        // groups an older version left. Before the mappings are read: their members are fetched again in this run. Those
        // that stay this sync are left out of the uploads below (ContactLabels.staleGroupRows).
        removeGroupsGoneFromProton(account, parentAccountName, provider, contactLabels, allContacts)

        // Before the mappings are read: it can unlink a mapping from a dead row, and the download
        // below must see that to bring the contact back in this same run.
        purgeAbandonedTombstones(account, parentAccountName, provider)
        purgePartialWrites(account, provider)
        settleLostAnswers(account, parentAccountName, provider, allContacts)

        // Get existing sync mappings (keyed by parentAccountName for DB consistency)
        val existingMappings = contactSyncDao.getAllByAccount(parentAccountName)
            .associateBy { it.protonContactId }
        SyncLog.d(TAG, "Existing mappings: ${existingMappings.size}")

        val serverContactIds = allContacts.map { it.id }.toSet()

        // Collect locally dirty raw contact IDs to detect conflicts
        val dirtyRawContactIds = mutableSetOf<Long>()
        val dirtyCursor = provider.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(ContactsContract.RawContacts._ID),
            "${ContactsContract.RawContacts.DIRTY} = 1 AND " +
                "${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND " +
                "${ContactsContract.RawContacts.ACCOUNT_TYPE} = ?",
            arrayOf(account.name, account.type),
            null
        )
        dirtyCursor?.use { c -> while (c.moveToNext()) dirtyRawContactIds.add(c.getLong(0)) }

        // Contacts found too large to write to this phone, skipped until they change on Proton.
        val downloadHolds = ContactDownloadHolds.all(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName
        )
        val newlyHeld = mutableListOf<String>()

        val plan = planHeaders(
            account, parentAccountName, provider, allContacts, existingMappings, dirtyRawContactIds,
            downloadHolds, filterSession, nameModeReapply, nameModeOwed,
            groupDrift = contactsWithGroupDrift(
                account, parentAccountName, provider, allContacts, existingMappings, dirtyRawContactIds, contactLabels
            )
        )
        runNotes?.groupsRead = contactLabels.phoneGroups
        runNotes?.nameLayout = plan.nameLayoutScope
        val toFetch = plan.toFetch
        val backfillOnly = plan.backfillOnly
        val rejudgeNoWrite = plan.rejudgeNoWrite
        val conflictUseRemote = plan.conflictUseRemote
        val activeConflictIds = plan.activeConflictIds
        val skipped = plan.skipped
        val conflicts = plan.conflicts
        // For "use remote" contacts, clear their dirty flag before download
        for (contactMeta in conflictUseRemote) {
            val existing = existingMappings[contactMeta.id]
            if (existing?.androidRawContactId != null) {
                SyncUtils.clearContactDirtyFlag(provider, account, existing.androidRawContactId, TAG)
            }
        }
        SyncLog.i(TAG, "Contacts to fetch: ${toFetch.size}, unchanged: $skipped, conflicts: $conflicts")

        val fetched = fetchContactDetails(parentAccountName, toFetch)
        settleUnreadContacts(parentAccountName, toFetch, existingMappings)

        // The contacts the name mode has reached in this pass, or never will (B-113), and those this pass wrote (B-092).
        val nameLayoutSettled = HashSet<String>()
        val written = HashSet<String>()
        val synced = applyFetchedContacts(
            account, parentAccountName, provider, syncResult, fetched, existingMappings, contactLabels, nameMode,
            filterSession, downloadHolds, newlyHeld, activeConflictIds, backfillOnly, rejudgeNoWrite, nameLayoutSettled, written
        )

        reportTooLargeContacts(parentAccountName, allContacts, newlyHeld, downloadHolds.keys)

        SyncLog.i(TAG, "Contact sync done: synced=$synced, skipped=$skipped, total=${allContacts.size}")

        // The raw contacts this run could not remove from the phone although Proton no longer has them (B-018).
        val removalFailures = HashSet<Long>()
        // The contacts Proton deleted, then those a filter rule would remove (applyRemovals says why in this order): before
        // the orphan sweep below, so that sweep still sees these mappings with their android id intact.
        applyRemovals(account, parentAccountName, provider, syncResult, serverContactIds, existingMappings, removalFailures, filterSession)

        // The re-apply is done once the whole download pass has run. Settled here rather than at
        // the top so a sync that dies halfway tries again next time instead of leaving half the
        // address book in the old layout; what the pass did not reach is kept by contact (B-113).
        if (nameModeReapply || nameModeOwed.isNotEmpty()) {
            settleNameModeReapply(parentAccountName, nameMode, nameModeReapply, plan.nameLayoutScope, nameLayoutSettled)
        }

        sweepOrphanedLocalContacts(account, parentAccountName, provider, syncResult, filterSession, removalFailures)
        settleRemovalFailures(parentAccountName, provider, removalFailures)

        val uploadGroups = prepareUploadLabels(parentAccountName, contactLabels)

        // An open full re-sync's record, whatever started this run (B-092, 2.2.10): under Remote to Local the contacts this
        // run downloaded that the phone marked as changed are settled, ahead of the held-uploads check; every other change
        // goes up below as in any sync.
        settleResyncContacts(account, parentAccountName, provider, written, dirtyRawContactIds)

        // Two-way sync: upload locally modified contacts
        if (me.proton.sync.contacts.filter.ContactFilterSession
                .uploadsUnsafe(context, parentAccountName, contactLabels.fetched)
        ) {
            SyncLog.w(
                TAG,
                "Holding uploads for $parentAccountName this run: an upload rule tests group " +
                    "membership and the contact labels could not be read, so a contact it excludes " +
                    "would reach Proton and stay there"
            )
        } else {
            rewriteBasicFormContactDates(account, parentAccountName, provider, allContacts, activeConflictIds)
            val waiting = prepareForUpload(account, parentAccountName, provider, allContacts, contactLabels, uploadGroups.listed)
            uploadDirtyContacts(account, parentAccountName, provider, syncResult, activeConflictIds + waiting, uploadGroups, filterSession)
        }

        filterSession?.logSummary(parentAccountName)
        // Cleared only after a full pass, so a sync that dies partway leaves the flag set and the
        // next one re-evaluates rather than trusting half-applied verdicts.
        if (filterSession?.rulesChanged == true) {
            me.proton.sync.contacts.filter.ContactFilterStore.clearDirty(context, parentAccountName)
        }
    }

    /**
     * The one-time re-sign of the encrypted cards versions up to 2.2.7 signed over another text than they encrypted
     * (2.2.10, B-100, the owner's "Re-sign them once"; ContactCardResignPass), once the sync and its upload are done
     * (doPerformSync, after performContactsSync returned): a contact edited on the phone is signed by its own upload, and
     * one whose edit is still on the phone ([rawContactDirty]) is left to it. Only after a run that went through: one that
     * failed for the connection or the session (or Proton's contact list could not be read) leaves it to the next sync.
     */
    private suspend fun resignLegacyCards(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        syncSessionUid: String,
    ) {
        // What the pass keeps stays only while the account holds the session this sync started with (review finding
        // R7-ACC-REV-2): a backup restored over the account meanwhile may be another Proton identity.
        val phone = PhoneCopyStore(provider, account)
        ContactCardResignPass(context, apiClient, contactDecryptor, contactSyncDao, phone).runInSync(
            parentAccountName, { rawContactDirty(provider, account, it) == 1 }, syncResult
        ) { sessionManager.isAccountsSession(parentAccountName, syncSessionUid) }
        if (syncResult.stats.numIoExceptions == 0L) fillEmptyNumbers(parentAccountName, phone)
    }

    /**
     * Re-spells this account's birthdays and anniversaries still in the basic form ("19900215") to the extended one the
     * download writes since 2.2.1, in place and as the sync adapter ([ContactDateRewrite]). Called just before the
     * upload, so a provider that marks such a contact as edited after all sends it in this same run, rather than
     * holding it for a later conflict check. Skipped while uploads are held. Since 2.2.10 (B-092) a Remote-to-Local full
     * re-sync's runs reach it too, after their settle: its download wrote every contact in the extended form, so it finds
     * nothing to re-spell there. Never fails the sync: what is left is tried again next time, and a halt recorded for
     * this app version waits for an update.
     *
     * Only contacts whose phone copy is Proton's current one ([headers] through [ContactDateRewrite.isCurrent]) and that
     * are in no open conflict ([activeConflictIds]) are re-spelled: should one upload because of the provider, it then
     * sends what Proton already has, never an older copy over a newer edit. That holds while no edit reaches Proton
     * during this sync, as for any upload, and, for a record an upload up to 2.2.9 took from the phone's clock, while
     * that clock was within [ContactDateRewrite.CURRENT_SLACK_S] of Proton's.
     */
    private suspend fun rewriteBasicFormContactDates(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        headers: List<ContactMeta>,
        activeConflictIds: Set<String>,
    ) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val version = me.proton.sync.BuildConfig.VERSION_CODE
        val haltKey = SyncPreferences.contactDateRewriteHaltedKey(parentAccountName)
        val lateKey = SyncPreferences.contactDateRewriteLateKey(parentAccountName)
        try {
            if (prefs.getInt(haltKey, 0) == version) {
                SyncLog.i(
                    TAG,
                    "Contact dates for $parentAccountName: not tried in this app version, because a contact it " +
                        "re-spelled read as edited; tried again after an app update"
                )
                return
            }
            val rows = ContactDateRewrite.candidates(provider, account)
            if (rows.isEmpty()) return
            val serverTimes = headers.associate { it.id to it.modifyTime }
            val current = contactSyncDao.getAllByAccount(parentAccountName).mapNotNullTo(HashSet()) { m ->
                val rawId = m.androidRawContactId
                val serverTime = serverTimes[m.protonContactId]
                val isCurrent = serverTime != null && ContactDateRewrite.isCurrent(m.lastModified, serverTime)
                if (rawId != null && isCurrent && m.protonContactId !in activeConflictIds) rawId else null
            }
            val plan = ContactDateRewrite.plan(rows, current)
            // The rows plan() left out: their contact is in an open conflict, waits for a download or an upload, or has
            // a record an older version took from a phone clock far ahead of Proton's, which vouches for nothing.
            val held = rows.size - plan.size
            val heldText = "$held held while the phone's copy is not Proton's current one"
            if (plan.isEmpty()) {
                SyncLog.d(TAG, "Contact dates for $parentAccountName: none re-spelled ($heldText)")
                return
            }
            val outcome = ContactDateRewrite.apply(
                ContactDateRewrite.ProviderStore(provider, account),
                plan,
                struck = prefs.getInt(lateKey, 0) == version,
                strike = { prefs.edit().putInt(lateKey, version).commit() },
                halt = { prefs.edit().putInt(haltKey, version).commit() },
            )
            val counts = "(${outcome.waiting} wait for an unsent edit, ${outcome.changed} changed meanwhile, $heldText)"
            when {
                outcome.halted -> SyncLog.w(
                    TAG,
                    "Contact dates for $parentAccountName: stopped after ${outcome.written} re-spelled, because a contact " +
                        "it re-spelled reads as edited (by this phone, or by an edit at the same moment); tried again " +
                        "after an app update $counts"
                )
                outcome.late -> SyncLog.i(
                    TAG,
                    "Contact dates for $parentAccountName: ${outcome.written} re-spelled with dashes, the rest at a later " +
                        "sync, because a contact re-spelled earlier in this pass reads as edited; a second time in this " +
                        "app version stops the pass until an update $counts"
                )
                outcome.stopped -> SyncLog.i(
                    TAG,
                    "Contact dates for $parentAccountName: ${outcome.written} re-spelled with dashes, the rest at a later " +
                        "sync, because a contact changed at the same moment $counts"
                )
                outcome.deferred -> SyncLog.i(
                    TAG,
                    "Contact dates for $parentAccountName: ${outcome.written} re-spelled with dashes, the rest at the next " +
                        "sync (each sync's pass stays under a minute) $counts"
                )
                outcome.written + outcome.changed > 0 -> SyncLog.i(
                    TAG,
                    "Contact dates for $parentAccountName: ${outcome.written} birthday and anniversary dates re-spelled " +
                        "with dashes $counts"
                )
                else -> SyncLog.d(TAG, "Contact dates for $parentAccountName: none re-spelled $counts")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(
                TAG,
                "Contact dates for $parentAccountName: stopped early (${e.javaClass.simpleName}); dates already " +
                    "re-spelled stay, the rest at a later sync"
            )
        }
    }

    /**
     * Which row a downloaded card goes into: the mapped row, [NEW_ROW] for a fresh insert, or null
     * for "write nothing".
     *
     * Never into a deleted row, where Proton's card would sit invisible. A deleted row that is still
     * DIRTY holds a deletion made on the phone after this sync took its snapshot, so nothing is
     * written and the upload sends that deletion, or, where Proton's copy changed as well, leaves it
     * to the next sync, which asks ([passesConflictGate]). One that is not dirty is a deletion nobody will
     * send any more (typically "use Proton's version" on a conflict for a contact deleted on the
     * phone, whose flag was cleared to discard the local change), so it is removed and the contact
     * is written as a new row: the user's choice takes effect in this run. Writing into it instead
     * left the contact missing until a later sync, and a provider that re-flags rows the sync adapter
     * writes (Samsung does) turned the choice into a deletion on Proton. A mapped row that no longer
     * exists at all also gets a new row, and so does one that belongs to a different account (a
     * stale id after Contacts storage was cleared can point at, say, a Google contact, which must
     * never receive Proton's card). If the row cannot be read or removed, nothing is written this
     * run: the mapping keeps its old modify time, so the next sync fetches the contact again, and a
     * dead row left behind is restored by [purgeAbandonedTombstones].
     *
     * Nor into a live row that is DIRTY (2.2.10): the header pass sends none of those here, so it was
     * edited on the phone since, in the seconds to minutes its fetch took. Through 2.2.9 Proton's
     * version was written over that edit, and its flag cleared, with no sign to the user. Noted for
     * the run ([runNotes]); [passesConflictGate] and [leaveToItsEdit] say what becomes of the edit.
     */
    private fun downloadTargetFor(provider: ContentProviderClient, account: Account, rawContactId: Long?): Long? {
        if (rawContactId == null) return NEW_ROW
        data class RowState(val deleted: Int, val dirty: Int, val accountName: String?, val accountType: String?)
        val state = try {
            provider.query(
                ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, rawContactId),
                arrayOf(
                    ContactsContract.RawContacts.DELETED, ContactsContract.RawContacts.DIRTY,
                    ContactsContract.RawContacts.ACCOUNT_NAME, ContactsContract.RawContacts.ACCOUNT_TYPE
                ),
                null, null, null
            )?.use { c -> if (c.moveToFirst()) RowState(c.getInt(0), c.getInt(1), c.getString(2), c.getString(3)) else null }
                ?: return NEW_ROW
        } catch (e: Exception) {
            SyncLog.w(TAG, "Not writing raw contact $rawContactId this sync: it could not be read (${e.message})")
            return null
        }
        if (state.accountName != account.name || state.accountType != account.type) {
            SyncLog.w(TAG, "Raw contact $rawContactId belongs to another account; writing the contact as a new row")
            return NEW_ROW
        }
        if (state.deleted == 0 && state.dirty != 1) return rawContactId
        if (state.dirty == 1) {
            if (state.deleted == 0) runNotes?.foundEdited(rawContactId)
            SyncLog.i(
                TAG,
                "Not writing raw contact $rawContactId: " +
                    (if (state.deleted == 0) "edited" else "deleted") + " on the phone while this sync fetched it from Proton"
            )
            return null
        }
        return try {
            // The directory URI with an _ID selection, not the item URI: ContactsProvider2 ignores the
            // selection on a raw-contact item delete, and the DELETED/DIRTY re-check must hold.
            val removed = provider.delete(
                SyncUtils.asCallerSyncAdapter(ContactsContract.RawContacts.CONTENT_URI, account),
                "${ContactsContract.RawContacts._ID} = ? AND ${ContactsContract.RawContacts.DELETED} = 1 AND " +
                    "${ContactsContract.RawContacts.DIRTY} = 0",
                arrayOf(rawContactId.toString())
            )
            if (removed > 0) NEW_ROW else {
                SyncLog.w(TAG, "Not writing raw contact $rawContactId this sync: its deleted row changed while it was checked")
                null
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Not writing raw contact $rawContactId this sync: its deleted row could not be removed (${e.message})")
            null
        }
    }

    /**
     * Remove deleted raw contacts that nothing will ever process: DELETED=1 but DIRTY=0.
     *
     * A deletion made on the phone leaves a tombstone with DIRTY=1, and the upload turns it into a
     * delete on Proton and then removes the row. A tombstone whose DIRTY was cleared without that
     * happening is invisible to the upload (it selects DIRTY rows only) and stays forever. Forced
     * Remote→Local runs before v1.10.57 made them in bulk: the local wipe of older versions left
     * a tombstone per contact, and the flag clearing that followed reset DIRTY on every row. One
     * test phone carried 1254 of them.
     *
     * Most have no mapping and are simply removed. A tombstone a mapping still points to is a
     * contact that has already vanished from the phone (a deleted raw contact leaves its
     * aggregate) while it is still on Proton, and nothing would ever change that: the download skips
     * it as unchanged, or writes Proton's changes into the invisible row. Two paths made them: a
     * phone deletion whose upload threw (the flag was cleared anyway, fixed alongside this), and
     * "use Proton's version" on a conflict for a contact deleted on the phone. Which outcome the
     * user wanted cannot be told from the row, so the repair is the one that loses nothing: the row
     * is removed and the mapping unlinked, and the download restores the contact from Proton in
     * this same run. A contact the user still does not want can simply be deleted again.
     */
    private suspend fun purgeAbandonedTombstones(account: Account, parentAccountName: String, provider: ContentProviderClient) {
        try {
            val deadRows = "${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND ${ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND " +
                "${ContactsContract.RawContacts.DELETED} = 1 AND ${ContactsContract.RawContacts.DIRTY} = 0"
            val ids = mutableListOf<Long>()
            provider.query(
                ContactsContract.RawContacts.CONTENT_URI,
                arrayOf(ContactsContract.RawContacts._ID),
                deadRows,
                arrayOf(account.name, account.type),
                null
            )?.use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) }
            if (ids.isEmpty()) return

            // Unlink first, then delete. The other order stranded a mapping for good if anything
            // failed in between (the contacts provider process dying on a later chunk, or this
            // process being killed): its row was gone, so no later pass could find it again. This
            // order leaves at worst an unmapped dead row, which the next pass removes.
            val dead = ids.toHashSet()
            var restored = 0
            for (mapping in contactSyncDao.getAllByAccount(parentAccountName)) {
                val rawId = mapping.androidRawContactId ?: continue
                if (rawId !in dead) continue
                contactSyncDao.upsert(mapping.copy(androidRawContactId = null))
                restored++
            }

            var purged = 0
            for (chunk in ids.chunked(400)) {
                purged += provider.delete(
                    SyncUtils.asCallerSyncAdapter(ContactsContract.RawContacts.CONTENT_URI, account),
                    "$deadRows AND ${ContactsContract.RawContacts._ID} IN (${chunk.joinToString(",") { "?" }})",
                    (listOf(account.name, account.type) + chunk.map { it.toString() }).toTypedArray()
                )
            }
            SyncLog.i(
                TAG,
                "Removed $purged abandoned deleted contact row(s) for ${account.name}" +
                    if (restored > 0) "; restoring $restored contact(s) that are still on Proton" else ""
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not remove abandoned deleted contact rows: ${e.message}")
        }
    }

    /**
     * The Remote to Local settle of a full re-sync's record, when one of the contacts is open (FullResyncContacts.settle,
     * B-092, 2.2.10): the contacts this run downloaded ([writtenIds], Proton ids, read as their rows through the mappings)
     * that the phone marked as changed since, and that were not dirty when the run started ([dirtyAtStart]), have their
     * marks cleared instead of being uploaded back, unless they no longer hold what their download left (R10-REV-2): the user
     * edited one that was back on the phone, minutes before the rest of the address book, and through 2.2.9 that edit was
     * signed off with the provider's marks and never sent. It goes up below. Of a contact whose photo the provider had not
     * stored yet when its download was done, the photo aside (R10B-REV-3): once stored, late, it read as an edit, and the
     * phone's smaller copy went up and replaced Proton's photo. A contact created on the phone during the run
     * keeps its mark: through 2.2.9 the forced run cleared it, and the next sync's orphan sweep then deleted it. Under a
     * Local to Remote record nothing happens here.
     *
     * Remote to Local re-fetches every contact, and Samsung's ContactsProvider flipped DIRTY=1 on rows the sync adapter
     * inserted (v1.4.17; a display photo's write marks its contact some 70 ms later, which the download waits for since
     * 1.10.61): left alone, the next sync uploads every one of them back. The wipe has already hard-deleted every contact
     * that came from Proton, so the rows dirty at the start are contacts created or edited on the phone and not uploaded
     * yet: they go up below, in this run (through 2.2.9 at the next sync).
     */
    private suspend fun settleResyncContacts(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        writtenIds: Set<String>,
        dirtyAtStart: Set<Long>
    ) {
        val record = FullResyncRuns.open(context, parentAccountName, FullResyncRecord.TYPE_CONTACTS, TAG) ?: return
        if (!record.remoteToLocal) return
        val written = if (writtenIds.isEmpty()) emptySet() else contactSyncDao.getAllByAccount(parentAccountName)
            .filter { it.protonContactId in writtenIds }.mapNotNullTo(HashSet()) { it.androidRawContactId }
        val phone = PhoneCopyStore(provider, account)
        FullResyncContacts.settle(provider, account, record, written, dirtyAtStart, TAG) { rawContactId ->
            runNotes?.downloadLeft(rawContactId)?.let { phone.holds(rawContactId, it) } == true
        }
    }

    /**
     * The contacts to take off the phone: those Proton no longer has ([applyServerDeletions]), then those a filter rule
     * would remove ([applyFilterRemovals]). One step of performContactsSync since 2.2.10, so that the filter removals'
     * failures reach the run's stats without that big suspend function passing one more argument (its dex size).
     *
     * The filter removals sit here on purpose: after the server-deletion path, so the two prompts cannot interleave, and
     * before the orphan sweep (performContactsSync), so that sweep still sees these mappings with their android id intact
     * and leaves them alone.
     *
     * Unlike a server deletion a filter removal is never applied unprompted, however few contacts are involved. There the
     * destructive input is a glitch in someone else's data and the guard's job is to catch an implausible shrink; here it
     * is a rule the user typed, and a rule that is one condition away from correct can quietly empty an address book.
     */
    private suspend fun applyRemovals(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        serverContactIds: Set<String>,
        existingMappings: Map<String, me.proton.sync.db.entities.ContactSyncEntity>,
        removalFailures: MutableSet<Long>,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?
    ) {
        applyServerDeletions(account, parentAccountName, provider, syncResult, serverContactIds, existingMappings, removalFailures)
        applyFilterRemovals(account, parentAccountName, provider, filterSession, existingMappings, syncResult)
    }

    /**
     * Apply the deletions the server reports, behind [me.proton.sync.RemoteDeletionGuard]. A contact the phone could not
     * remove keeps its mapping, so the next sync tries again, and is reported ([reportRemovalFailed]) and added to
     * [removalFailures] (B-018). One the user confirmed with "Delete from phone" stays confirmed until it is removed or no
     * longer needs removing, so it is never asked about again (2.2.10, related to B-020): until then the answer was
     * cleared after the run whatever the removals did, and ten or more failed removals that were still half the mappings
     * were asked about again. The decision is the pure RemoteDeletionGuard.planRemovals.
     */
    private suspend fun applyServerDeletions(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        serverContactIds: Set<String>,
        existingMappings: Map<String, me.proton.sync.db.entities.ContactSyncEntity>,
        removalFailures: MutableSet<Long>
    ) {
        // Delete contacts no longer on server, but CONFIRM before a *suspicious* shrink instead of
        // silently skipping (which left genuinely-deleted contacts stuck on the phone forever). A
        // small/normal shrink deletes immediately; a large one (server empty, or >=10 AND >=50%) is
        // held and the user is asked: Delete from phone / Keep on phone. See RemoteDeletionGuard.
        val gType = me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS
        val toDelete = contactsToRemove(parentAccountName, serverContactIds, existingMappings)
        val confirmed = me.proton.sync.RemoteDeletionGuard.confirmedIds(context, gType, parentAccountName)
        // Of the contacts on the phone: one that is not on it (a rule keeps it off, or its row vanished) made a large deletion look small.
        val onPhone = existingMappings.values.count { it.androidRawContactId != null }
        val plan = me.proton.sync.RemoteDeletionGuard.planRemovals(
            toDelete.keys, confirmed, me.proton.sync.RemoteDeletionGuard.pendingIds(context, gType, parentAccountName),
            serverContactIds.size, onPhone
        )
        settleServerDeletionQuestion(parentAccountName, plan.hold, onPhone, serverContactIds, confirmed, toDelete.size)
        val failed = HashSet<String>()
        for ((protonId, mapping) in toDelete) {
            if (protonId !in plan.remove) continue
            val rawId = mapping.androidRawContactId ?: continue
            try {
                // Deleted on Proton = deleted on the phone, also with an unsent edit (owner, 2026-12-10). A row
                // this account no longer has (0) is gone already: the mapping goes either way.
                val removed = removeRawContact(provider, account, rawId, onlyClean = false)
                contactSyncDao.deleteByProtonId(parentAccountName, protonId)
                if (removed > 0) syncResult.stats.numDeletes++
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Until 2.2.10 only logged, and tried again at every sync while every sync reported success.
                SyncLog.e(TAG, "Failed to delete contact $protonId", e)
                reportRemovalFailed(parentAccountName, syncResult, rawId, e)
                removalFailures += rawId
                failed += protonId
            }
        }
        // Records of contacts neither here nor on Proton: nothing else ends them. Not by an empty list, which may be a glitch.
        if (serverContactIds.isNotEmpty()) for ((protonId, mapping) in existingMappings) {
            if (mapping.androidRawContactId == null && protonId !in serverContactIds) contactSyncDao.deleteByProtonId(parentAccountName, protonId)
        }
        // The confirmed ones not removed stay confirmed; the others were removed or no longer need removing.
        me.proton.sync.RemoteDeletionGuard.settleConfirmed(context, gType, parentAccountName, confirmed, failed)
        // A collision prompt about one of the removed contacts, and its answer, go with it (2.2.10).
        ContactConflictPrompts.forgetContacts(context, parentAccountName, plan.remove - failed)
    }

    /**
     * The mapped contacts Proton no longer lists, with a row on the phone and not kept on it with "Keep on phone", after
     * the guard's sets were brought in line with Proton's list: held, kept and confirmed ids Proton lists again go from
     * them, after a "Delete from phone" given before 2.2.10 was made confirmed ids (RemoteDeletionGuard
     * .adoptLegacyApproval). A held contact no longer among them (its row went meanwhile) leaves the question too (2.2.10):
     * the question's count and its answer cover only contacts still to be removed, as the calendar's stale-hold sweep keeps
     * its own; until then it stayed held, counted on the account card, and a "Keep on phone" kept its id for good.
     */
    private fun contactsToRemove(
        parentAccountName: String,
        serverContactIds: Set<String>,
        existingMappings: Map<String, me.proton.sync.db.entities.ContactSyncEntity>
    ): Map<String, me.proton.sync.db.entities.ContactSyncEntity> {
        val gType = me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS
        me.proton.sync.RemoteDeletionGuard.adoptLegacyApproval(context, gType, parentAccountName)
        me.proton.sync.RemoteDeletionGuard.prunePending(context, gType, parentAccountName, serverContactIds)
        me.proton.sync.RemoteDeletionGuard.pruneKept(context, gType, parentAccountName, serverContactIds)
        me.proton.sync.RemoteDeletionGuard.pruneConfirmed(context, gType, parentAccountName, serverContactIds)
        val keptContacts = me.proton.sync.RemoteDeletionGuard.keptIds(context, gType, parentAccountName)
        val gone = existingMappings.filter { (protonId, m) ->
            protonId !in serverContactIds && m.androidRawContactId != null && protonId !in keptContacts
        }
        val stale = me.proton.sync.RemoteDeletionGuard.pendingIds(context, gType, parentAccountName) - gone.keys
        if (stale.isNotEmpty()) me.proton.sync.RemoteDeletionGuard.forgetPending(context, gType, parentAccountName, stale)
        return gone
    }

    /**
     * The question about [hold], the contacts deleted on Proton that this sync holds for the user's answer: asked while
     * there are any, else settled (no question waits, the prompt goes). The prompt shows the question as stored after the
     * hold (RemoteDeletionGuard.promptStoredQuestion, 2.2.10): an answer given since this sync planned leaves nothing of
     * [hold] to ask, and a prompt with this sync's count came back with nothing behind it. Logs counts only.
     */
    private fun settleServerDeletionQuestion(
        parentAccountName: String,
        hold: Set<String>,
        mapped: Int,
        serverContactIds: Set<String>,
        confirmed: Set<String>,
        gone: Int
    ) {
        val gType = me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS
        if (hold.isEmpty()) {
            me.proton.sync.RemoteDeletionGuard.clearPending(context, gType, parentAccountName)
            SyncNotificationHelper.cancelRemoteDeletionPrompt(context, parentAccountName, gType)
            return
        }
        me.proton.sync.RemoteDeletionGuard.addPending(context, gType, parentAccountName, hold)
        me.proton.sync.RemoteDeletionGuard.promptStoredQuestion(context, gType, parentAccountName)
        SyncLog.w(
            TAG,
            "Held ${hold.size} server-side contact deletion(s) for confirmation (of $mapped mapped; $gone gone from " +
                "Proton, ${confirmed.size} confirmed with Delete from phone before; server now lists ${serverContactIds.size})"
        )
    }

    /**
     * Remove from the phone the contacts a filter rule now excludes, never without asking first. Since 2.2.10 a "Delete
     * from phone" confirms exactly the contacts it was given for (RemoteDeletionGuard.confirmedIds): a removal that fails
     * keeps that answer and is tried again at the next sync without asking, until its third failure gives it up
     * ([settleFilterRemovals]), and the contacts no answer covers are asked about in the same sync.
     */
    private suspend fun applyFilterRemovals(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
        existingMappings: Map<String, me.proton.sync.db.entities.ContactSyncEntity>,
        syncResult: SyncResult
    ) {
        if (filterSession != null && filterSession.applies) {
            val filterType = me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS_FILTER
            // A "Delete from phone" given before 2.2.10 (a flag over the held contacts): confirmed ids from now on.
            me.proton.sync.RemoteDeletionGuard.adoptLegacyApproval(context, filterType, parentAccountName)
            val confirmed = me.proton.sync.RemoteDeletionGuard.confirmedIds(context, filterType, parentAccountName)
            // The complete "are these still excluded?" answer, rescued contacts included, which is what
            // may release a hold. It is deliberately NOT the set to ask about; see planFilterRemovals.
            val stillExcluded = filterSession.stillExcluded

            // Only the contacts it is legitimate to ask about may be held, counted or deleted: excluded, on
            // the phone, and NOT rescued by an earlier "Keep on phone". Holding stillExcluded instead put a
            // rescued id straight back into the pending set, so the prompt returned on the next sync for
            // ever, and a later approval then deleted a contact the user had explicitly rescued.
            val plan = me.proton.sync.contacts.filter.planFilterRemovals(
                pending = me.proton.sync.RemoteDeletionGuard.pendingIds(context, filterType, parentAccountName),
                stillExcluded = stillExcluded,
                toAsk = filterSession.pendingRemovals.keys,
                confirmed = confirmed
            )
            if (plan.prune.isNotEmpty()) {
                me.proton.sync.RemoteDeletionGuard.prunePending(context, filterType, parentAccountName, plan.prune)
            }
            val failed = if (plan.delete.isEmpty()) emptyMap() else {
                removeApprovedFilterContacts(account, parentAccountName, provider, plan.delete, existingMappings)
            }
            settleFilterRemovals(parentAccountName, syncResult, confirmed, failed)

            if (plan.clear) {
                // Nothing left to ask: every excluded contact is one the user rescued, or confirmed, or the rules
                // released them all. The prompt must go away rather than be re-posted saying zero.
                me.proton.sync.RemoteDeletionGuard.clearPending(context, filterType, parentAccountName)
                SyncNotificationHelper.cancelRemoteDeletionPrompt(context, parentAccountName, filterType)
            } else {
                me.proton.sync.RemoteDeletionGuard.addPending(context, filterType, parentAccountName, plan.ask)
                // As stored (2.2.10): an answer given while this sync removed the confirmed ones holds nothing more,
                // and a prompt with this sync's count came back with nothing behind it.
                me.proton.sync.RemoteDeletionGuard.promptStoredQuestion(context, filterType, parentAccountName)
                // The count only. This used to append up to eight display names, which put contact
                // names into the log on every sync until the prompt was answered.
                SyncLog.w(
                    TAG,
                    "Contact filter would remove ${plan.ask.size} contact(s) from the phone; holding for confirmation"
                )
            }
        } else if (
            filterQuestionOrAnswerStands(parentAccountName) &&
            me.proton.sync.contacts.filter.ContactFilterStore.load(context, parentAccountName).isInactive
        ) {
            // The rules that asked the question are gone, so the question goes with them. Everything
            // above is reached only while rules apply, so switching filtering off used to strand the
            // prompt: it went on asking to remove contacts that nothing excludes any more, and it could
            // not be answered either, because approving it sets a flag that only the branch above reads.
            // Since 2.2.10 the removals already confirmed go too: nothing excludes those contacts any more.
            //
            // Deliberately not on filterSession == null alone. A session suppressed because the contact
            // labels could not be read is also null, and withdrawing on that would throw away a pending
            // question on a network error. Only the stored rules being inactive settles it.
            val stranded = me.proton.sync.RemoteDeletionGuard
                .pendingIds(context, me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS_FILTER, parentAccountName)
            me.proton.sync.RemoteDeletionGuard
                .clearPending(context, me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS_FILTER, parentAccountName)
            forgetFilterConfirmations(parentAccountName)
            SyncNotificationHelper.cancelRemoteDeletionPrompt(
                context, parentAccountName, me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS_FILTER
            )
            SyncLog.i(TAG, "Contact filtering is off; withdrew the prompt asking about ${stranded.size} contact(s)")
        }
    }

    /** Whether a filter removal question waits, or a "Delete from phone" given to one is not carried out yet (2.2.10). */
    private fun filterQuestionOrAnswerStands(parentAccountName: String): Boolean {
        val t = me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS_FILTER
        return me.proton.sync.RemoteDeletionGuard.pendingIds(context, t, parentAccountName).isNotEmpty() ||
            me.proton.sync.RemoteDeletionGuard.confirmedIds(context, t, parentAccountName).isNotEmpty()
    }

    /** The filter removals "Delete from phone" confirmed, and their failure counts, dropped: filtering is off (2.2.10). */
    private fun forgetFilterConfirmations(parentAccountName: String) {
        val t = me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS_FILTER
        val confirmed = me.proton.sync.RemoteDeletionGuard.confirmedIds(context, t, parentAccountName)
        me.proton.sync.RemoteDeletionGuard.settleConfirmed(context, t, parentAccountName, confirmed, emptySet())
        me.proton.sync.contacts.filter.FilterRemovalFailures.forgetAll(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName
        )
    }

    /**
     * After the confirmed filter removals of this sync ([failed]: those it could not carry out, Proton id to raw contact
     * id): each failure fails the run with its reason and counts a strike (FilterRemovalFailures). A failed one stays
     * confirmed and is tried again at the next sync without asking, until its third failure gives it up: then the question
     * comes back, which is this flow's only notice. The others of [confirmed] were removed, or no longer need removing
     * (the rules released them, the row went, or it holds an edit not sent yet, whose answer B-107 spends). Logs counts
     * and ids only. Off the suspend functions, for the ART limits.
     */
    private fun settleFilterRemovals(
        parentAccountName: String,
        syncResult: SyncResult,
        confirmed: Set<String>,
        failed: Map<String, Long>
    ) {
        val t = me.proton.sync.RemoteDeletionGuard.TYPE_CONTACTS_FILTER
        val outcome = me.proton.sync.contacts.filter.FilterRemovalFailures.settle(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName, failed
        )
        if (failed.isNotEmpty()) {
            syncResult.stats.numIoExceptions += failed.size
            SyncUtils.recordSwallowedFailure("contacts", parentAccountName, me.proton.sync.contacts.filter.FilterRemovalFailures.REASON)
        }
        me.proton.sync.RemoteDeletionGuard.settleConfirmed(context, t, parentAccountName, confirmed, outcome.stillConfirmed)
        if (failed.isNotEmpty()) {
            SyncLog.w(
                TAG,
                "Contact filter could not remove ${failed.size} confirmed contact(s) from the phone: " +
                    "${outcome.stillConfirmed.size} tried again at the next sync without asking, " +
                    "${outcome.givenUp.size} given up after ${me.proton.sync.contacts.filter.FilterRemovalFailures.GIVE_UP_AT} " +
                    "failures and asked about again"
            )
        }
    }

    /**
     * Take the contacts whose removal the user approved off the phone (B-107, B-049).
     *
     * As the sync adapter, so no tombstone is written: a plain delete sets DELETED=1, and the upload phase would read
     * that as "the user deleted this" and delete the contact on Proton. And only while the row holds no phone edit
     * Proton has not had yet: DIRTY = 0 is part of the delete's own selection, so an edit made after this sync's
     * snapshot is not deleted unsent either. A row with such an edit (a phone deletion too: a tombstone is DIRTY)
     * stays linked for the upload below, which sends it, and its recorded verdict goes: the next sync judges the
     * contact again from Proton's copy, the edit included, and asks again only if a rule still excludes it. That
     * approval is spent; it was given for the contact as it was. Through 2.2.7 such an edit was deleted with the row,
     * unsent.
     *
     * The count is read, not assumed: a delete that matched nothing used to be logged as a removal (B-049).
     *
     * Returns the removals that failed, Proton id to raw contact id (2.2.10): one that threw, or matched nothing although
     * the row is there with no edit. Their approval stays, and the next sync tries them again without asking
     * ([settleFilterRemovals]); until 2.2.10 it was spent after the run whatever happened, and the same question came back.
     */
    private suspend fun removeApprovedFilterContacts(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        approved: Set<String>,
        existingMappings: Map<String, me.proton.sync.db.entities.ContactSyncEntity>
    ): Map<String, Long> {
        val removed = mutableListOf<String>()
        val leftOnPhone = mutableListOf<String>()
        val failed = LinkedHashMap<String, Long>()
        for (protonId in approved) {
            val rawId = existingMappings[protonId]?.androidRawContactId ?: continue
            try {
                // The removal-fault fixture of B-018's device check reaches these removals too (debug builds only).
                ContactRemovalFailures.failIfDebugFault(rawId)
                // The directory URI with a selection: the provider ignores the selection on a row URI, and the
                // DIRTY guard would silently go.
                val deleted = provider.delete(
                    SyncUtils.asCallerSyncAdapter(ContactsContract.RawContacts.CONTENT_URI, account),
                    "${ContactsContract.RawContacts._ID} = ? AND ${ContactsContract.RawContacts.DIRTY} = 0",
                    arrayOf(rawId.toString())
                )
                val outcome = me.proton.sync.contacts.filter.filterRowOutcome(
                    deleted, if (deleted > 0) null else rawContactDirty(provider, account, rawId)
                )
                when (outcome) {
                    me.proton.sync.contacts.filter.FilterRowOutcome.REMOVED,
                    me.proton.sync.contacts.filter.FilterRowOutcome.GONE -> {
                        // The row must never be left alive with a mapping that has no android id, because the
                        // orphan sweep below hard-deletes exactly that shape without a prompt. Read fresh, so what
                        // this run's hold recorded (its verdict, the names from the card) is kept as written.
                        val current = contactSyncDao.getByProtonId(parentAccountName, protonId)
                            ?: existingMappings[protonId]
                        if (current != null) contactSyncDao.upsert(current.copy(androidRawContactId = null))
                        removed += protonId
                    }
                    me.proton.sync.contacts.filter.FilterRowOutcome.EDITED -> leftOnPhone += protonId
                    me.proton.sync.contacts.filter.FilterRowOutcome.UNMATCHED -> {
                        failed[protonId] = rawId
                        SyncLog.w(
                            TAG,
                            "Filtered contact $protonId: raw contact $rawId is on the phone with no pending edit, " +
                                "but the delete matched nothing; it is tried again at the next sync"
                        )
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.e(TAG, "Failed to remove filtered contact $protonId from the phone", e)
                failed[protonId] = rawId
            }
        }
        if (leftOnPhone.isNotEmpty()) {
            for (chunk in leftOnPhone.chunked(500)) contactSyncDao.clearSyncTags(parentAccountName, chunk)
            SyncLog.i(
                TAG,
                "Contact filter left ${leftOnPhone.size} contact(s) on the phone: edited there and not on Proton " +
                    "yet; asked about again after the upload"
            )
        }
        SyncLog.i(TAG, "Contact filter removed ${removed.size} contact(s) from the phone (still on Proton)")
        // A collision prompt about one of them, and its answer, asked about the copy that went (2.2.10).
        ContactConflictPrompts.forgetContacts(context, parentAccountName, removed)
        return failed
    }

    /**
     * The DIRTY flag of raw contact [rawId] of [account], or null when the row is not there. No cursor from the
     * provider reads as 1, an edit: the row then stays linked and is asked about again, which loses nothing.
     */
    private fun rawContactDirty(provider: ContentProviderClient, account: Account, rawId: Long): Int? {
        val cursor = provider.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(ContactsContract.RawContacts.DIRTY),
            "${ContactsContract.RawContacts._ID} = ? AND ${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND " +
                "${ContactsContract.RawContacts.ACCOUNT_TYPE} = ?",
            arrayOf(rawId.toString(), account.name, account.type),
            null
        ) ?: return 1
        return cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else null }
    }

    /**
     * Remove raw contact [rawId] of [account] as the sync adapter (no tombstone): the number of rows removed, 0 when this
     * account has no such row. Through the RawContacts directory with a selection, as the purge of abandoned rows does,
     * never RawContacts/<id>, which ContactsProvider2 deletes whatever account the row belongs to: a stale id after the
     * Contacts storage was cleared can name another account's contact (2.2.10, B-018). [onlyClean]: only while the row
     * holds no edit not sent yet (DIRTY = 0), for a row that exists nowhere else once removed.
     */
    private fun removeRawContact(provider: ContentProviderClient, account: Account, rawId: Long, onlyClean: Boolean): Int {
        ContactRemovalFailures.failIfDebugFault(rawId)
        return provider.delete(
            SyncUtils.asCallerSyncAdapter(ContactsContract.RawContacts.CONTENT_URI, account),
            "${ContactsContract.RawContacts._ID} = ? AND ${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND " +
                "${ContactsContract.RawContacts.ACCOUNT_TYPE} = ?" +
                if (onlyClean) " AND ${ContactsContract.RawContacts.DIRTY} = 0" else "",
            arrayOf(rawId.toString(), account.name, account.type)
        )
    }

    /**
     * A contact this phone could not remove although Proton no longer has it ([cause]: the provider's failure). It is
     * tried again at the next sync, as before; since 2.2.10 its first [ContactRemovalFailures.MAX_REPORTED_FAILURES]
     * failures fail their run with the reason, and the later ones are logged and named by the lasting notice
     * ([settleRemovalFailures]) instead (B-018). Off the suspend functions that call it, for the ART limits.
     */
    private fun reportRemovalFailed(parentAccountName: String, syncResult: SyncResult, rawContactId: Long, cause: Exception) {
        val failures = ContactRemovalFailures.recordFailure(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName, rawContactId
        )
        if (ContactRemovalFailures.failsRun(failures)) {
            syncResult.stats.numIoExceptions++
            SyncUtils.recordSwallowedFailure("contacts", parentAccountName, ContactRemovalFailures.REASON, cause)
        } else {
            SyncLog.w(
                TAG,
                "Raw contact $rawContactId could not be removed from the phone $failures times; it is tried again at every " +
                    "sync, and no longer fails it after ${ContactRemovalFailures.MAX_REPORTED_FAILURES}"
            )
        }
    }

    /**
     * After this run's removals ([failedNow]: the raw contacts it could not remove): the failures of the others are
     * forgotten (removed, or no longer to be removed), and the lasting notice is posted when one reached its third
     * failure since a sync last settled it, brought up to date while still shown when one left, and withdrawn once none
     * is left (ContactDeletionFailures.notice), naming each contact as the refused-deletions notice does (B-018). Names
     * appear in the notification only, never in the log.
     */
    private fun settleRemovalFailures(parentAccountName: String, provider: ContentProviderClient, failedNow: Set<Long>) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        ContactRemovalFailures.retain(prefs, parentAccountName) { it in failedNow }
        val now = ContactRemovalFailures.failedForGood(prefs, parentAccountName)
        val notice = ContactDeletionFailures.notice(ContactRemovalFailures.noticedIds(prefs, parentAccountName), now) {
            SyncNotificationHelper.isContactRemovalsFailedShown(context, parentAccountName)
        }
        if (notice == ContactDeletionFailures.Notice.CANCEL) {
            SyncNotificationHelper.cancelContactRemovalsFailed(context, parentAccountName)
        } else if (notice == ContactDeletionFailures.Notice.POST) {
            SyncNotificationHelper.notifyContactRemovalsFailed(
                context, parentAccountName, now.sorted().map { displayNameOf(provider, it) }
            )
        }
        ContactRemovalFailures.rememberNoticed(prefs, parentAccountName, now)
    }

    /**
     * Delete local rows that belong to nothing: no mapping, not held back by a rule, not refused.
     *
     * Reads the mappings fresh rather than taking the caller's snapshot, because the download pass has
     * just written new ones and a stale snapshot would delete contacts it had only now created.
     *
     * A row the phone could not remove is tried again at the next sync, as before, and since 2.2.10 reported
     * ([reportRemovalFailed]) and added to [removalFailures] (B-018). Only while it is still clean: a row the user edited
     * after this sweep read the rows is left for the upload, which sends it as a new contact.
     */
    private suspend fun sweepOrphanedLocalContacts(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
        removalFailures: MutableSet<Long>
    ) {
        // Remove local contacts that have no sync mapping and don't exist on the server.
        // These are orphaned contacts from failed uploads or deleted remote contacts.
        // DIRTY=1 contacts are pending upload (e.g., user just created locally) — never delete those.
        val allLocalIds = mutableListOf<Long>()
        provider.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(ContactsContract.RawContacts._ID),
            "${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND ${ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND ${ContactsContract.RawContacts.DELETED} = 0 AND ${ContactsContract.RawContacts.DIRTY} = 0",
            arrayOf(account.name, account.type),
            null
        )?.use { c ->
            while (c.moveToNext()) allLocalIds.add(c.getLong(0))
        }
        val mappings = contactSyncDao.getAllByAccount(parentAccountName)
        val mappedAndroidIds = mappings.mapNotNull { it.androidRawContactId }.toSet()

        // Contacts the upload filter declined to send. They have no mapping (they were never on
        // Proton) and they are not dirty (the upload path cleared the flag), which is exactly the
        // shape this sweep deletes. Without this they would be destroyed one sync after the user
        // created them. Pruned to what still exists, so the set cannot grow without bound.
        val keptLocalIds = me.proton.sync.contacts.filter.ContactFilterStore
            .keptLocalIds(context, parentAccountName)
        if (keptLocalIds.isNotEmpty()) {
            val filteringReallyOff = filterSession == null &&
                me.proton.sync.contacts.filter.ContactFilterStore
                    .load(context, parentAccountName).isInactive
            if (filteringReallyOff) {
                // Only when the rules themselves are gone. A session suppressed because the contact
                // labels could not be read is also null, and releasing on that would push contacts
                // an upload rule is holding back straight to Proton on a transient network error,
                // where nothing ever takes them off again. With the rules genuinely gone, these
                // are not dirty and have no mapping, so without this they would sit on the phone
                // for ever: never uploaded, and invisible to a rules change (there are no rules).
                SyncLog.i(TAG, "Contact filtering is off; releasing ${keptLocalIds.size} held-back contacts for upload")
                val reopened = markKeptLocalDirty(account, provider, keptLocalIds)
                // Only the rows that are genuinely open again lose their protection. One the provider
                // refused to mark is still unmapped and still clean, which is the exact shape the orphan
                // sweep hard-deletes, and it exists nowhere else: no mapping, nothing on Proton, no
                // tombstone. It keeps its protection until a later run can re-open it.
                me.proton.sync.contacts.filter.ContactFilterStore
                    .retainKeptLocal(context, parentAccountName, keptLocalIds - reopened)
            } else if (filterSession != null && filterSession.rulesChanged) {
                // The rules changed, so these have to be judged again. They are not dirty, so the
                // upload phase would never look at them; marking them dirty puts them back in its
                // path this same run, and the upload filter either sends them or re-adds them.
                markKeptLocalDirty(account, provider, keptLocalIds)
            } else {
                me.proton.sync.contacts.filter.ContactFilterStore.retainKeptLocal(
                    context, parentAccountName, keptLocalIds.intersect(allLocalIds.toSet())
                )
            }
        }

        // Exempt from the sweep everything that was protected when this run began.
        //
        // The protection used to be dropped in the branch above, on the theory that marking those
        // rows dirty handed them to the upload phase. It does not: allLocalIds was already
        // snapshotted with DIRTY = 0, so the rows stay in it, and uploadDirtyContacts runs *after*
        // this sweep. Clearing the set therefore deleted every contact the upload filter had
        // deliberately saved, with no prompt and no copy on Proton, one sync after any rule edit.
        // The stored set is left alone here and rewritten by the upload phase, which is the only
        // place that knows whether a contact still needs protecting.
        // And contacts created on the phone that Proton kept refusing: they exist nowhere else.
        val refusedIds = refusedCreateIds(account, parentAccountName, provider)
        val unmappedIds = allLocalIds.filter { it !in mappedAndroidIds && it !in keptLocalIds && it !in refusedIds }
            .let { StartOverContacts.mayGo(context, provider, account, parentAccountName, it, mappedAndroidIds) { copiesByUid(account, provider, mappings) } }
        if (unmappedIds.isNotEmpty()) {
            SyncLog.i(TAG, "Removing ${unmappedIds.size} orphaned local contacts (no mapping, not on server)")
            for (id in unmappedIds) {
                try {
                    if (removeRawContact(provider, account, id, onlyClean = true) > 0) syncResult.stats.numDeletes++
                } catch (e: Exception) {
                    SyncLog.e(TAG, "Failed to delete orphaned contact $id", e)
                    reportRemovalFailed(parentAccountName, syncResult, id, e)
                    removalFailures += id
                }
            }
        }
    }

    /**
     * The names of the labels Proton has, which the upload phase uses to make a label for a group made on the phone.
     * Read again here, as the download pass can take minutes; when that read fails, the names this sync read at its start
     * ([labels]), and none when both failed, as before.
     *
     * Until 2.2.10 this step also deleted on Proton every label whose name no live phone group had, and marked every
     * contact of the account for upload. By name: a group the sync could not make on the phone (a provider error) had
     * its label deleted on Proton too, and a label Proton web made later under the name of a group deleted on the phone
     * was deleted at every sync. A group deleted on the phone is now sent by its id at the start of the sync
     * (syncContactLabels, B-111), and Proton takes the label off its contacts itself, so nothing is uploaded for it.
     * Since 2.2.10 it also hands on the groups an older version made that this sync left on the phone
     * (ContactLabels.staleGroupRows), which the uploads leave out ([UploadGroups]).
     */
    private suspend fun prepareUploadLabels(parentAccountName: String, labels: ContactLabels): UploadGroups {
        val existingLabelNames = mutableMapOf<String, String>()
        // The phone's groups that stand for a label, by the name an upload gives them: unread at the start, web can have renamed one.
        val own: Map<String, String?> = if (labels.fetched) labels.names.entries.associate { (id, name) -> name to id }
            else labels.phoneGroups.orEmpty().filter { !it.deleted && it.sourceId != null }.associate { (it.syncedName ?: it.title).orEmpty() to it.sourceId }
        try {
            val response = apiClient.getContactLabels(parentAccountName)
            val list = response.body()?.labels
            if (response.isSuccessful && list != null) {
                list.forEach { existingLabelNames[it.name] = it.id }
                return UploadGroups(existingLabelNames, labels.staleGroupRows, own.filter { (name, id) -> list.none { it.id == id && it.name == name } }.keys, listed = list.mapTo(HashSet()) { it.id })
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Non-fatal: the names read at the start of the sync stand in.
        }
        labels.names.forEach { (id, name) -> existingLabelNames[name] = id }
        return UploadGroups(existingLabelNames, labels.staleGroupRows, if (labels.fetched) emptySet() else own.keys)
    }

    /**
     * What the uploads of one sync know of the groups (B-111, 2.2.10): [labelNames], the names of the labels Proton has, each
     * with its id (createMissingLabels makes a label for any other group an upload names, and adds it), and [staleGroupRows],
     * the groups an older version made that this sync left on the phone, which an upload leaves out of CATEGORIES
     * ([resolveGroupTitle]). One object, so the large upload functions carry no more variables than before (the ART
     * and coroutine limits).
     */
    private class UploadGroups(
        val labelNames: MutableMap<String, String>, val staleGroupRows: Set<Long>,
        /** The names of the phone's linked groups that this sync could not confirm on Proton: a contact in one waits (2.2.11). */
        val unsure: Set<String> = emptySet(),
        /** The ids of the labels Proton listed right before the upload; null when that read failed. */
        val listed: Set<String>? = null
    ) {
        /**
         * Proton refused a new label in this sync with Code 2027 ("Cannot edit contact groups": a plan without contact
         * groups, 2.2.10): createMissingLabels asks for no other one, and a group made on the phone stays on it.
         */
        var labelsRefused = false
    }


    /** A contact header from the listing, together with the detail fetched for it. */
    private data class FetchedContact(
        val meta: ContactMeta,
        val detail: me.proton.sync.api.models.ContactDetail
    )

    /**
     * Fetch the cards of the contacts that need downloading.
     *
     * A handful of contacts are fetched one by one in parallel; more than that goes through the paginated
     * bulk export, with a per-contact fallback for anything the export did not return.
     */
    private suspend fun fetchContactDetails(
        parentAccountName: String,
        toFetch: List<ContactMeta>
    ): List<FetchedContact> {
        // Fetch contact details using bulk export endpoint (50 per page instead of N+1 individual calls)
        val fetched = mutableListOf<FetchedContact>()
        val metaById = toFetch.associateBy { it.id }

        // Small incremental fetch: skip paginated bulk export and fetch the specific IDs directly.
        // The export endpoint scans the full contact list 50-at-a-time; for a handful of known IDs
        // it can take many pages on large accounts (over a thousand contacts) before reaching them.
        val SMALL_FETCH_THRESHOLD = 10
        if (toFetch.size in 1..SMALL_FETCH_THRESHOLD) {
            SyncLog.i(TAG, "Small fetch (${toFetch.size} contacts) - using individual GETs in parallel")
            val semaphore = Semaphore(PARALLEL_FETCHES)
            coroutineScope {
                val deferreds = toFetch.map { meta ->
                    async {
                        semaphore.withPermit {
                            val detail = fetchContactDetail(parentAccountName, meta.id)
                            if (detail != null) FetchedContact(meta, detail) else null
                        }
                    }
                }
                fetched.addAll(deferreds.awaitAll().filterNotNull())
            }
        } else {
            var exportPage = 0
            var hasMore = toFetch.isNotEmpty()
            while (hasMore) {
                val exportResponse = apiClient.exportContacts(parentAccountName, page = exportPage, pageSize = 50)
                if (!exportResponse.isSuccessful) {
                    SyncLog.e(TAG, "Export contacts page $exportPage failed: HTTP ${exportResponse.code()}${exportResponse.protonErrorSuffix()}")
                    break
                }
                val exportedContacts = exportResponse.body()?.contacts ?: emptyList()
                for (contact in exportedContacts) {
                    val meta = metaById[contact.id]
                    if (meta != null) {
                        fetched.add(FetchedContact(meta, contact))
                    }
                }
                if ((exportPage + 1) % 2 == 0 || fetched.size == toFetch.size) {
                    SyncLog.i(TAG, "Progress: ${fetched.size}/${toFetch.size} contacts fetched (page $exportPage)")
                }
                // Stop when all needed contacts found or no more pages
                hasMore = exportedContacts.size >= 50 && fetched.size < toFetch.size
                exportPage++
                kotlinx.coroutines.delay(100) // Rate limit between pages
            }
        }

        // Fallback: fetch individually any contacts missed by export
        if (fetched.size < toFetch.size) {
            val fetchedIds = fetched.map { it.meta.id }.toSet()
            val missed = toFetch.filter { it.id !in fetchedIds }
            SyncLog.i(TAG, "Export missed ${missed.size} contacts, fetching individually")
            for (contactMeta in missed) {
                val detail = fetchContactDetail(parentAccountName, contactMeta.id)
                if (detail != null) fetched.add(FetchedContact(contactMeta, detail))
                kotlinx.coroutines.delay(100)
            }
        }

        SyncLog.i(TAG, "Fetched ${fetched.size}/${toFetch.size} contact details")
        return fetched
    }

    /**
     * Decrypt every fetched card and write it to the phone, one contact at a time.
     *
     * Holds the download-path protections: an unsent local edit is never overwritten, a contact too large
     * for the provider is held instead of half-written, and a cancelled sync stops without clearing
     * anything. [newlyHeld] and [activeConflictIds] are the caller's own collections, because the phases
     * after this one read them: a contact this pass writes leaves [activeConflictIds] (2.2.10, R10-REV-1),
     * the phone having taken Proton's newer version, and any other keeps its upload waiting. So is
     * [nameLayoutSettled] (B-113): every contact
     * written, and every one there is nothing to write for, ever (no card, a rule keeps it off the phone, a card
     * that does not decrypt with every key loaded). A contact whose card did not decrypt for want of a key, that
     * holds an unsent edit, or that the pass did not reach is not in it.
     *
     * @return how many contacts were written.
     */
    private suspend fun applyFetchedContacts(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        fetched: List<FetchedContact>,
        existingMappings: Map<String, me.proton.sync.db.entities.ContactSyncEntity>,
        /** Proton's groups and the phone group each was written as, from [syncContactLabels]. */
        contactLabels: ContactLabels,
        nameMode: ContactNameMode,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
        downloadHolds: Map<String, ContactDownloadHolds.Hold>,
        newlyHeld: MutableList<String>,
        activeConflictIds: MutableSet<String>,
        backfillOnly: Set<String>,
        rejudgeNoWrite: Set<String>,
        nameLayoutSettled: MutableSet<String>,
        /** The contacts this pass wrote to the phone: a Remote-to-Local full re-sync settles only those (B-092). */
        written: MutableSet<String>
    ): Int {
        // Apply fetched contacts to Android (must be sequential for ContentProvider)
        var synced = 0
        for ((contactMeta, contactDetail) in fetched) {
            // Check if sync was cancelled before processing each contact
            if (Thread.currentThread().isInterrupted) {
                SyncLog.i(TAG, "Sync interrupted after applying $synced contacts, will resume next sync")
                break
            }
            val step = applyFetchedContact(
                account, parentAccountName, provider, syncResult, contactMeta, contactDetail, existingMappings,
                contactLabels, nameMode, filterSession, downloadHolds, newlyHeld, activeConflictIds, backfillOnly,
                rejudgeNoWrite
            )
            if (step == ContactStep.STOPPED) break
            if (step == ContactStep.WRITTEN) {
                synced++
                syncResult.stats.numInserts++
                written += contactMeta.id
                activeConflictIds -= contactMeta.id
            }
            if (step.settlesNameLayout) nameLayoutSettled += contactMeta.id
            // Every contact this pass handles, written or not, has Proton's groups recorded (B-110): a group change is
            // looked at once, not fetched again at every sync because a write was declined or the card did not read.
            // Except a card that did not decrypt for want of a key (2.2.9, noteUndecryptableContact): the next sync,
            // with the key back, fetches it again for that group change, as it does one the phone's storage failed for,
            // one edited on the phone meanwhile and one a rule holds for the user's answer (2.2.10, ContactStep). A
            // contact written records them with its own row (writeFetchedContact), as far as this sync could write
            // them (2.2.10). And only in a sync that could read the labels (R10B-REV-2): in another no group change was
            // looked for (contactsWithGroupDrift), so one recorded here never came down, and the phone's next edit undid it.
            if (step.recordsGroups && contactLabels.fetched) recordServerLabels(parentAccountName, contactMeta)
        }
        runNotes?.aheadSummary()?.let { SyncLog.i(TAG, it) }
        reportDownloadFailure(parentAccountName, syncResult)
        return synced
    }

    /**
     * Fails the run, once, when a contact did not come down because Proton did not answer for it or the phone's contacts
     * storage failed (ContactsRunNotes.downloadFailed, 2.2.10, R10-REV-6). Until then it was only logged and the run reported
     * success: an address book whose download broke off at an HTTP 503 was short of hundreds of contacts, and the account's
     * card showed a sync that had gone through. Such a contact comes down with the next sync, which Android now asks for.
     * Non-suspend, off applyFetchedContacts.
     */
    private fun reportDownloadFailure(parentAccountName: String, syncResult: SyncResult) {
        val failure = runNotes?.downloadFailure ?: return
        syncResult.stats.numIoExceptions++
        if (failure.reason != null) SyncUtils.recordSwallowedFailure("contacts", parentAccountName, failure.reason, failure.cause)
    }

    /**
     * How one fetched contact ended ([applyFetchedContact]): whether the pass records Proton's groups for it (B-110: a
     * written contact's own row does that, a card that did not decrypt for want of a key and a stopped pass do not) and
     * whether the name mode has reached it, or never will (B-113).
     */
    private enum class ContactStep(val recordsGroups: Boolean, val settlesNameLayout: Boolean) {
        /** Written to the phone. */
        WRITTEN(recordsGroups = false, settlesNameLayout = true),
        /** Nothing to write, for good: no card, a rule keeps it off the phone, a card no key of the account opens, the phone holds it all. */
        LEFT(recordsGroups = true, settlesNameLayout = true),
        /** Not written this time: an edit from before this sync, a write the phone declined, a failure. */
        HELD(recordsGroups = true, settlesNameLayout = false),
        /**
         * Not written: the user edited it on the phone while it was fetched (2.2.10). What the download was to bring it, a
         * group or a name the repair took off, stays recorded as owed until that edit is dealt with.
         */
        EDITED(recordsGroups = false, settlesNameLayout = false),
        /**
         * Not written: a contact rule excludes it, and whether it may go from the phone waits for the user's answer (B-107).
         * As [LEFT] until the review of round 10 (R10-REV-5), Proton's groups counted as taken and the name mode as applied,
         * so after "Keep on phone" the contact kept its old groups there, and a name the repair took off on Proton, for good.
         */
        HELD_FOR_ANSWER(recordsGroups = false, settlesNameLayout = false),
        /** Not looked at ([lookAgain]): whether a rule keeps the phone's copy from Proton cannot be judged this run. The next sync looks again. */
        HELD_FOR_RULES(recordsGroups = false, settlesNameLayout = false),
        /** Its card did not decrypt while a key was missing: the next sync, with the key back, tries again. */
        RETRY_FOR_KEY(recordsGroups = false, settlesNameLayout = false),
        /**
         * The phone's contacts storage or the connection failed, not this contact (a provider that died mid-sync, 2.2.10):
         * the next sync tries again, and this one says that it failed ([reportDownloadFailure]). As [HELD] through 2.2.9, a
         * group change on Proton counted as looked at though nothing was written, so the phone kept the old groups, and its
         * next edit of the contact sent those to Proton.
         */
        RETRY(recordsGroups = false, settlesNameLayout = false),
        /** The sync was stopped: the pass ends here. */
        STOPPED(recordsGroups = false, settlesNameLayout = false),
    }

    /**
     * Decrypt one fetched contact and write it to the phone, or record it without writing ([recordWithoutWriting]);
     * [applyFetchedContacts]' loop body, split out in 2.2.10 so that loop stays small (the ART and coroutine limits).
     * Never throws but for an Error: every failure is logged and counted here, and comes back as its [ContactStep].
     */
    private suspend fun applyFetchedContact(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        contactMeta: ContactMeta,
        contactDetail: me.proton.sync.api.models.ContactDetail,
        existingMappings: Map<String, me.proton.sync.db.entities.ContactSyncEntity>,
        contactLabels: ContactLabels,
        nameMode: ContactNameMode,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
        downloadHolds: Map<String, ContactDownloadHolds.Hold>,
        newlyHeld: MutableList<String>,
        activeConflictIds: MutableSet<String>,
        backfillOnly: Set<String>,
        rejudgeNoWrite: Set<String>
    ): ContactStep {
        val existing = existingMappings[contactMeta.id]
        return try {
            val card = decodeFetchedCard(parentAccountName, contactDetail) ?: return leaveUnread(parentAccountName, contactMeta)

            val memberships = ContactGroupLinks.memberships(
                contactMeta.labelIds, contactLabels.groupRowIds, contactLabels.fetched, contactLabels.groupless
            )

            // Recorded ahead of Proton (2.2.10): its card settles the record first, by which everything below goes.
            // As does that of one recorded a little later, fetched for its groups, a rule or the name mode (2.2.13), unless its rows
            // are left alone anyway: a backfill, or an edit of it that waits, now too.
            val look = existing != null && (runNotes?.recordedAhead(contactMeta.id) == true || runNotes?.recordedLater(contactMeta, existing) == true &&
                contactMeta.id !in backfillOnly && contactMeta.id !in rejudgeNoWrite && existing.androidRawContactId?.let { rawContactDirty(provider, account, it) } == 0)
            val mapping = if (existing == null || !look) existing
                else lookAgain(account, parentAccountName, provider, contactMeta, card, existing, nameMode, filterSession, activeConflictIds)
                    ?: return ContactStep.HELD_FOR_RULES

            val held = recordWithoutWriting(
                parentAccountName, contactMeta, card.vCard, mapping, existingMappings, filterSession,
                backfillOnly, rejudgeNoWrite
            )
            if (held != null) return held
            // Fetched for that alone, and the phone holds all Proton has: its rows stay.
            if (runNotes?.onlyRecordedAhead(contactMeta.id) == true && mapping?.lastModified == contactMeta.modifyTime) return ContactStep.LEFT
            if (mapping != null && runNotes?.copyUnchanged(contactMeta, mapping) == true) {
                writeGroupsOnly(account, provider, contactMeta, card.vCard, mapping, memberships, contactLabels, nameMode, filterSession)?.let { return it }
            }
            writeFetchedContact(
                account, parentAccountName, provider, syncResult, contactMeta, card.vCard, mapping,
                memberships, nameMode, filterSession, downloadHolds, newlyHeld, activeConflictIds,
                contactLabels.phoneGroups.orEmpty().filter { it.onlyOnPhone }.map { it.rowId }.toSet()
            )
        } catch (e: NotImplementedError) {
            SyncLog.w(TAG, "Crypto not implemented, skipping contact ${contactMeta.id}: ${e.message}")
            ContactStep.HELD
        } catch (e: kotlinx.coroutines.CancellationException) {
            SyncLog.d(TAG, "Sync cancelled during contact ${contactMeta.id}")
            ContactStep.STOPPED
        } catch (e: Exception) {
            if (e is InterruptedException || e.cause is InterruptedException
                || e.cause is kotlinx.coroutines.CancellationException) {
                SyncLog.d(TAG, "Sync interrupted during contact apply phase")
                return ContactStep.STOPPED
            }
            if (e is me.proton.sync.crypto.ContactDecryptionFailed) {
                // Every key loaded: it never decrypts here, so the name mode has nothing to wait for (B-113).
                if (noteUndecryptableContact(parentAccountName, contactMeta.id, e, syncResult)) ContactStep.RETRY_FOR_KEY
                else leaveUnread(parentAccountName, contactMeta)
            } else {
                SyncLog.e(TAG, "Failed to sync contact ${contactMeta.id}", e)
                syncResult.stats.numSkippedEntries++
                if (!ContactUploadRefusals.isPassingThrow(e)) return ContactStep.HELD
                runNotes?.downloadFailed("A contact from Proton could not be written to this phone", e)
                ContactStep.RETRY
            }
        }
    }

    /**
     * A contact left as it is on the phone because a card of it did not decrypt (ContactDecryptionFailed, 2.2.9). Until
     * 2.2.9 it was only skipped, and the run reported success, also while a user key was missing. When a key is missing
     * (DecryptionFailures.reported) it is now a failure of the run, which says so, and the account's keys are read again
     * by the next sync; with every key loaded it is skipped with a log line, as one encrypted to a key the account no
     * longer has. A reported one is fetched again by the next sync for whatever brought it: a change on Proton keeps its
     * old recorded modify time, a group change keeps Proton's groups unrecorded, a new name mode keeps it owed (since
     * 2.2.10, ContactNameReapply, B-113: through 2.2.9 the mode's flag went at the end of the pass and it kept its old
     * layout), and a new contact has no mapping yet. Logged without the stack: a missing key fails every contact
     * encrypted to it.
     */
    private fun noteUndecryptableContact(parentAccountName: String, contactId: String, e: Exception, syncResult: SyncResult): Boolean {
        if (!me.proton.sync.DecryptionFailures.reported(SyncUtils.keysIncomplete(parentAccountName))) {
            SyncLog.w(TAG, "Contact $contactId left unchanged on the phone, though every key of the account loaded: ${e.message}")
            syncResult.stats.numSkippedEntries++
            return false
        }
        SyncLog.w(TAG, "Contact $contactId left unchanged on the phone: ${e.message}")
        syncResult.stats.numIoExceptions++
        SyncUtils.invalidateKeyCache(parentAccountName)
        SyncUtils.recordSwallowedFailure("contacts", parentAccountName, me.proton.sync.DecryptionFailures.contactsReason())
        return true
    }

    /**
     * The end of a pass that re-applied the name mode [mode] ([flagSet]: the account's flag asked for it, else only the
     * contacts still owed): what of [scope] it did not settle ([settled]) is kept for the next sync (ContactNameReapply,
     * B-113, 2.2.10), and the flag goes, unless the user chose another mode while this pass ran: that one is re-applied by
     * the next sync. Through 2.2.9 the flag went at the end of the pass whatever became of each contact, so a contact
     * whose card did not decrypt for want of a key kept its old layout. Not suspend, for the ART limits.
     */
    private fun settleNameModeReapply(
        parentAccountName: String,
        mode: ContactNameMode,
        flagSet: Boolean,
        scope: Set<String>,
        settled: Set<String>
    ) {
        val owed = ContactNameReapply.next(scope, settled)
        ContactNameReapply.store(androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName, owed)
        if (flagSet && ContactNameMode.of(context, parentAccountName) == mode) ContactNameMode.clearReapply(context, parentAccountName)
        SyncLog.i(
            TAG,
            "Contact name mode $mode: done with ${scope.size - owed.size} contact(s) of $parentAccountName" +
                if (owed.isEmpty()) "" else "; ${owed.size} left for a later sync (not fetched, not decrypted for want " +
                    "of a key, an edit not sent yet, a contact rule's question not answered yet, or the sync stopped)"
        )
    }

    /**
     * What the header pass decided for every contact on the server, before anything is fetched.
     *
     * [activeConflictIds]: the contacts on the phone of which Proton has a version the phone has not taken. It stays
     * mutable on purpose: the apply pass takes out each one it writes and adds those it holds, and the upload pass then
     * skips exactly the ones left.
     */
    private data class HeaderPlan(
        val toFetch: List<ContactMeta>,
        val backfillOnly: Set<String>,
        val rejudgeNoWrite: Set<String>,
        val conflictUseRemote: List<ContactMeta>,
        val activeConflictIds: MutableSet<String>,
        val skipped: Int,
        val conflicts: Int,
        /** The contacts this run had to re-apply the name mode to (B-113; ContactNameReapply.next). */
        val nameLayoutScope: Set<String> = emptySet()
    )

    /**
     * Decide from the headers alone what to fetch, what to skip and what is in conflict.
     *
     * Every contact goes through the filter verdict first, and a contact held back for being too large
     * keeps the timestamp it had, so nothing is lost by skipping it.
     */
    private suspend fun planHeaders(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        allContacts: List<ContactMeta>,
        existingMappings: Map<String, me.proton.sync.db.entities.ContactSyncEntity>,
        dirtyRawContactIds: Set<Long>,
        downloadHolds: Map<String, ContactDownloadHolds.Hold>,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
        nameModeReapply: Boolean,
        /** The contacts an earlier pass of the name mode's re-apply did not reach (B-113, ContactNameReapply). */
        nameModeOwed: Set<String>,
        /** Contacts whose groups on the phone differ from Proton's (B-110; [contactsWithGroupDrift]). */
        groupDrift: Set<String>
    ): HeaderPlan {
        // Partition into contacts that need fetching vs ones we can skip
        val toFetch = mutableListOf<ContactMeta>()
        /** Contacts fetched only to record what their card said; see the note at the skip below. */
        val backfillOnly = mutableSetOf<String>()
        // Fetched to be re-judged, but carrying an unsent local edit, so the card must not be
        // written to the phone. See the header-phase branch that fills this.
        val rejudgeNoWrite = mutableSetOf<String>()
        val conflictUseRemote = mutableListOf<ContactMeta>() // User chose "use remote"
        val activeConflictIds = mutableSetOf<String>() // Proton ids the upload leaves alone (passesConflictGate)
        val tally = HeaderTally()
        val nameLayoutScope = HashSet<String>()
        for (contactMeta in allContacts) {
            val existing = existingMappings[contactMeta.id]
            // Changed on Proton since the phone last took it: its upload waits until this run has written that version
            // (applyFetchedContacts), whatever keeps it from that, unless the user said "Keep mine" (routeHeader). Until
            // the review of round 10 (R10-REV-1) only a collision or a declined write held it, so an edit made while this run
            // worked replaced, unasked, a version whose fetch had failed or that waited behind a contact rule's question.
            if (existing?.androidRawContactId != null && existing.lastModified < contactMeta.modifyTime) activeConflictIds += contactMeta.id
            val step = judgeHeaderFilter(
                parentAccountName, contactMeta, existing, filterSession,
                localEditPending = existing?.androidRawContactId?.let { it in dirtyRawContactIds } == true
            )

            // The mode reaches the contacts Proton has no structured name for: every one after a change of the mode, and
            // since 2.2.10 those an earlier pass did not reach (B-113), until written with it. One on the phone that a contact
            // rule holds for the user's answer stays owed, for a "Keep on phone" (R10-REV-5).
            val reapplyName = (nameModeReapply || contactMeta.id in nameModeOwed) && existing != null && existing.serverHasN != 1
            if (reapplyName && (step != HeaderFilterStep.CONSUMED || existing.androidRawContactId != null)) nameLayoutScope += contactMeta.id
            if (step == HeaderFilterStep.CONSUMED) continue
            routeHeader(
                parentAccountName, provider, contactMeta, existing, dirtyRawContactIds, downloadHolds,
                filterStale = step == HeaderFilterStep.STALE, nameModeReapply = reapplyName,
                groupsDrifted = contactMeta.id in groupDrift,
                toFetch = toFetch, backfillOnly = backfillOnly, rejudgeNoWrite = rejudgeNoWrite,
                conflictUseRemote = conflictUseRemote, activeConflictIds = activeConflictIds, tally = tally
            )
        }
        // Add "use remote" conflicts to the fetch list — they'll be downloaded and overwrite local
        toFetch.addAll(conflictUseRemote)
        if (tally.regrouped > 0) {
            SyncLog.i(
                TAG,
                "Fetching ${tally.regrouped} contact(s) again: their groups changed on Proton, or their phone copy is owed Proton's " +
                    "(a group an older version left, a name the repair took off)"
            )
        }
        if (tally.aheadOfProton.isNotEmpty()) {
            SyncLog.i(
                TAG,
                "Fetching ${tally.aheadOfProton.size} contact(s) again, once: an upload of a version before 2.2.10 recorded them by " +
                    "this phone's clock, which ran ahead of Proton's, so an edit made on Proton since may not have come down"
            )
        }
        runNotes = ContactsRunNotes(allContacts, asked = tally.inConflict, ahead = tally.aheadOfProton)
        // Every collision still open is known now, and each has its prompt, posted again above, or its "Skip": every other
        // prompt and answer of the account goes (2.2.10), one about a contact that is gone included, but for the "Keep mine"
        // this run applies. Here and not when the sync is done: nothing after this pass posts another, and a sync that fails
        // later has swept all the same.
        ContactConflictPrompts.sweep(context, parentAccountName, tally.inConflict, tally.answered)
        return HeaderPlan(
            toFetch, backfillOnly, rejudgeNoWrite, conflictUseRemote, activeConflictIds,
            tally.skipped, tally.conflicts, nameLayoutScope
        )
    }

    /** Running totals of one upload pass, shared with the per-contact helpers. */
    private class UploadTally {
        var processedUpdates = 0

        /**
         * The phone copy of the contact being sent, as it was before its card was built, with what its upload leaves for
         * the step after Proton took it (2.2.10). Kept here for the same reason as [unexpectedEdits].
         */
        var phone = PhoneCopy(null, false, null)

        /**
         * The edits that failed this pass for a reason the phone did not expect (raw contact id, exception), counted once
         * the loop is done (settleUnexpectedEdits, 2.2.10, B-017's rule). Kept here rather than in a local of the upload,
         * whose suspend function would save it at each of its suspension points (the ART limits).
         */
        val unexpectedEdits = ArrayList<Pair<Long, Exception>>()

        /** The edits Proton answered with a server error (raw contact id), counted then too ([settleServerErrors], 2.2.12). */
        val serverErrors = LinkedHashMap<Long, ContactEditRefusals.ServerError>()
    }

    /**
     * Whether this contact may be uploaded at all, its deletion included: not while Proton has a version of it the phone has
     * not taken ([activeConflictIds]: changed on both sides, or changed on Proton and not written by this run, its download
     * failed, declined or held; R10-REV-1). A version Proton gets later still is found by the upload itself
     * ([listedCopy]).
     *
     * The user's answers are the header pass's alone ([routeHeader]), which applies one or, for a "Skip", holds the contact
     * here. Through 2.2.9 one still stored was applied here too: by definition about a contact this run did not find changed
     * on both sides, so a "Use Proton's" given to a prompt whose collision was over dropped an edit nobody had asked about.
     *
     * One held without a question was edited or deleted on the phone while this run worked. The next sync finds it changed on
     * both sides and asks, so the sync Android starts for the edit must not be taken for an echo of this one.
     *
     * @return false when the contact is to be skipped; the caller moves on to the next one.
     */
    private fun passesConflictGate(contact: DirtyContact, mapping: ContactSyncEntity?, activeConflictIds: Set<String>): Boolean {
        if (mapping == null || mapping.protonContactId !in activeConflictIds) return true
        if (runNotes?.askedAbout(mapping.protonContactId) == true) {
            SyncLog.i(TAG, "Skipping dirty contact ${contact.rawContactId} (active conflict, awaiting user decision)")
        } else {
            runNotes?.foundEdited(contact.rawContactId)
            SyncLog.i(TAG, "Skipping dirty contact ${contact.rawContactId}: Proton has a newer version of it that this sync did not take; the next sync asks which to keep")
        }
        return false
    }

    /**
     * Send a contact deleted on the phone to Proton, and drop the local tombstone once it is gone. Gone means Proton's
     * answer for this contact said so ([ContactDeletionFailures.answerOf]), not the HTTP status alone (B-014, 2.2.10): a
     * contact Proton refused inside a 200 lost its mapping and its tombstone, and came back with the next sync. One changed
     * on Proton after this run listed it waits ([changedBeforeDeletion], 2.2.10).
     */
    private suspend fun uploadLocalDeletion(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        rawContactId: Long,
        mapping: ContactSyncEntity
    ) {
        if (changedBeforeDeletion(parentAccountName, rawContactId, mapping.protonContactId)) {
            syncResult.stats.numSkippedEntries++
            return
        }
        // Contact was deleted locally — delete on server
        val response = apiClient.deleteContacts(
            parentAccountName,
            DeleteContactsRequest(ids = listOf(mapping.protonContactId))
        )
        val answer = if (response.isSuccessful) ContactDeletionFailures.answerOf(response.body(), mapping.protonContactId) else null
        if (answer != null && answer.verdict == ContactDeletionFailures.Verdict.REFUSED) {
            // The request went through, and Proton kept the contact: a refusal of the deletion itself, which stays
            // pending as an HTTP refusal does. Its Code and Error, as delete answers are logged (ProtonApiError).
            SyncLog.w(
                TAG,
                "Proton did not delete contact ${mapping.protonContactId}" +
                    me.proton.sync.api.ProtonApiError.format(answer.code, answer.error) + "; it stays pending"
            )
            reportDeletionNotSent(parentAccountName, syncResult, rawContactId, response.code(), null, answer.code)
        } else if (answer != null) {
            if (answer.verdict == ContactDeletionFailures.Verdict.ALREADY_GONE) {
                SyncLog.i(TAG, "Contact ${mapping.protonContactId} was already gone from Proton (Code ${answer.code}); removing its record here")
            }
            ContactDeletionFailures.forget(
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName, rawContactId
            )
            contactSyncDao.deleteByProtonId(parentAccountName, mapping.protonContactId)
            removeSentTombstone(account, provider, rawContactId)
            // Gone on both sides: a collision prompt about it, and its answer, go too (2.2.10).
            ContactConflictPrompts.forgetContacts(context, parentAccountName, listOf(mapping.protonContactId))
            syncResult.stats.numDeletes++
        } else {
            deletionNotTaken(parentAccountName, syncResult, rawContactId, mapping.protonContactId, response)
        }
    }

    /**
     * Whether contact [protonContactId], deleted on the phone ([rawContactId]), was changed on Proton after this run listed it,
     * minutes ago in a large upload: as for an edit ([listedCopy], R10-REV-1), nobody has asked about that change yet, so the
     * deletion waits, and the next sync asks. Through 2.2.9 it took the change with it. A copy that cannot be read holds
     * nothing: the deletion's own answer says what became of the contact.
     */
    private suspend fun changedBeforeDeletion(parentAccountName: String, rawContactId: Long, protonContactId: String): Boolean {
        val copy = apiClient.getContact(parentAccountName, protonContactId).body()?.contact ?: return false
        if (runNotes?.changedSinceListed(protonContactId, copy.modifyTime) != true) return false
        SyncLog.i(TAG, "Contact $protonContactId changed on Proton after this sync listed it: the deletion of contact $rawContactId waits for the next sync, which asks which to keep")
        recordAtMostListed(parentAccountName, protonContactId)
        runNotes?.foundEdited(rawContactId)
        return true
    }

    /**
     * The record of contact [protonContactId], changed on Proton after this run listed it, at most the time it was listed with
     * (2.2.10, R10B-REV-4), so that the next sync finds it changed on both sides and asks. One an upload of 2.2.9 left ahead of
     * Proton's time, by a phone clock running ahead, was at or after the new version's time too: with an edit or a deletion
     * waiting its card settles no such record ([lookAgain]), so the next sync took the contact for unchanged, and the edit or
     * the deletion replaced Proton's change after all, unasked.
     */
    private suspend fun recordAtMostListed(parentAccountName: String, protonContactId: String) {
        val listed = runNotes?.modifyTimeOf(protonContactId) ?: return
        contactSyncDao.lowerLastModified(parentAccountName, protonContactId, listed)
    }

    /**
     * A deletion Proton answered with a failure ([response], not a success). Silent until 2.0.2, while the tombstone stayed
     * and the delete was simply retried; the run then reported success until 2.2.0. Now it fails with the text the status
     * gives, for a refusal of the deletion itself on its first few syncs only (reportDeletionNotSent). The error body is
     * read once, for the log and for its Code: a human verification (422 with Code 9001) is the session's, not a refusal of
     * this deletion (2.2.10, ContactDeletionFailures.isRefusal). Non-suspend, off uploadLocalDeletion.
     */
    private fun deletionNotTaken(
        parentAccountName: String,
        syncResult: SyncResult,
        rawContactId: Long,
        protonContactId: String,
        response: retrofit2.Response<*>
    ) {
        val errorBody = try { response.errorBody()?.string() } catch (_: Exception) { null }
        SyncLog.w(
            TAG,
            "Could not delete contact $protonContactId on Proton: HTTP ${response.code()}" +
                me.proton.sync.api.ProtonApiError.describe(errorBody) + "; it stays pending"
        )
        reportDeletionNotSent(
            parentAccountName, syncResult, rawContactId, response.code(), null,
            errorCode = me.proton.sync.api.ProtonApiError.parse(errorBody)?.first
        )
    }

    /**
     * Remove the tombstone of a contact whose deletion reached Proton. A failure here is the phone's, after the deletion
     * went (2.2.10): it was taken for a deletion not sent ("retrying next sync"), while the tombstone, its mapping gone,
     * is removed by the next upload with the other unmapped tombstones.
     */
    private fun removeSentTombstone(account: Account, provider: ContentProviderClient, rawContactId: Long) {
        try {
            provider.delete(
                SyncUtils.asCallerSyncAdapter(
                    ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, rawContactId),
                    account
                ),
                null, null
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Deleted contact $rawContactId on Proton, but its deleted row stays until the next sync (${e.javaClass.simpleName})")
        }
    }

    /**
     * A contact deleted on the phone whose deletion did not reach Proton: Proton answered [httpCode], or the request
     * threw [cause] (and [httpCode] is null). It stays pending either way, as before. The run fails with the reason where
     * ContactDeletionFailures says so: every time for a request the network broke or a status about the connection or
     * the session, and on its first few syncs only for a refusal of the deletion itself, which is still sent again at
     * every sync but fails no further run. [protonCode]: the code Proton gave this contact in an answer whose status
     * was a success (B-014), a refusal of the deletion itself too. [errorCode]: the Code of Proton's error answer, which
     * tells a human verification from a refusal (2.2.10). Off the suspend functions that call it, for the ART limits.
     */
    private fun reportDeletionNotSent(
        parentAccountName: String,
        syncResult: SyncResult,
        rawContactId: Long,
        httpCode: Int?,
        cause: Throwable?,
        protonCode: Int? = null,
        errorCode: Int? = null
    ) {
        val refusals = if (httpCode != null && ContactDeletionFailures.isRefusal(httpCode, errorCode)) {
            ContactDeletionFailures.recordRefusal(
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName, rawContactId
            )
        } else 0
        if (ContactDeletionFailures.failsRun(httpCode, cause, refusals, errorCode)) {
            syncResult.stats.numIoExceptions++
            SyncUtils.recordSwallowedFailure("contacts", parentAccountName, ContactDeletionFailures.reason(httpCode, protonCode), cause)
        } else if (refusals > 0) {
            SyncLog.w(
                TAG,
                "Proton refused the deletion of contact $rawContactId $refusals times (HTTP $httpCode" +
                    (protonCode?.let { ", Code $it" } ?: "") + "); it stays pending, " +
                    "and no longer fails the sync after ${ContactDeletionFailures.MAX_REPORTED_REFUSALS}"
            )
        }
    }

    /**
     * Forget the refusals of deletions no longer pending: a deleted row that is not among this run's dirty contacts
     * ([dirtyContacts]) is gone, or nobody sends it any more. Its count must not go on to a row a cleared contacts
     * storage gives the same id.
     */
    private fun pruneDeletionRefusals(parentAccountName: String, dirtyContacts: List<DirtyContact>) {
        val pending = HashSet<Long>()
        for (dc in dirtyContacts) if (dc.deleted == 1) pending.add(dc.rawContactId)
        ContactDeletionFailures.retain(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName
        ) { it in pending }
    }

    /**
     * The lasting notice of contacts deleted on this phone whose deletion Proton refused for good (its third refusal and
     * on): posted when one joined since an upload last settled it, naming each contact as the rejected-contacts notice
     * does, brought up to date while still shown when one left, and withdrawn once none is left
     * (ContactDeletionFailures.notice). What it names is kept at the end, so an upload that stopped between a third
     * refusal and this step leaves the next one to post it. The deletions stay pending. Names appear in the
     * notification only, never in the log.
     */
    private fun noticeRefusedDeletions(parentAccountName: String, provider: ContentProviderClient) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val now = ContactDeletionFailures.refusedForGood(prefs, parentAccountName)
        val notice = ContactDeletionFailures.notice(ContactDeletionFailures.noticedIds(prefs, parentAccountName), now) {
            SyncNotificationHelper.isContactDeletionsRefusedShown(context, parentAccountName)
        }
        if (notice == ContactDeletionFailures.Notice.CANCEL) {
            SyncNotificationHelper.cancelContactDeletionsRefused(context, parentAccountName)
        } else if (notice == ContactDeletionFailures.Notice.POST) {
            SyncNotificationHelper.notifyContactDeletionsRefused(
                context, parentAccountName, now.sorted().map { deletedContactNameOf(provider, it) }
            )
        }
        ContactDeletionFailures.rememberNoticed(prefs, parentAccountName, now)
    }

    /**
     * The name of a contact deleted on this phone, for the user-facing notification only; never logged. Its name row
     * first, as [displayNameOf] reads it for the rejected-contacts notice. The contacts provider may no longer show the
     * rows of a contact deleted on the phone there, so then the name kept on the deleted raw contact itself, and only
     * where it came from the contact's name (DisplayNameSources.STRUCTURED_NAME), never an address, a number or a
     * company the phone shows in its place: nothing of the contact beyond what that notice names.
     */
    private fun deletedContactNameOf(provider: ContentProviderClient, rawContactId: Long): String? =
        displayNameOf(provider, rawContactId) ?: try {
            provider.query(
                ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, rawContactId),
                arrayOf(ContactsContract.RawContacts.DISPLAY_NAME_PRIMARY, ContactsContract.RawContacts.DISPLAY_NAME_SOURCE),
                null, null, null
            )?.use { c ->
                val fromName = c.moveToFirst() && !c.isNull(1) &&
                    c.getInt(1) == ContactsContract.DisplayNameSources.STRUCTURED_NAME
                if (fromName) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }

    /**
     * Build the card of a contact changed on the phone and send it to Proton, as an update or as part of
     * the next batch create.
     *
     * Returns early where the loop used to `continue`: the contact was deleted on the phone meanwhile
     * ([nothingToSend], 2.2.10), or a filter rule excludes it on the way up.
     */
    private suspend fun uploadModifiedContact(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        rawContactId: Long,
        mapping: ContactSyncEntity?,
        nameMode: ContactNameMode,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
        uploadGroups: UploadGroups,
        pendingCreates: MutableList<Pair<Long, List<ContactCard>>>,
        refusedCreates: MutableList<Pair<Long, String>>,
        tally: UploadTally,
        totalDirty: Int
    ) {
        // Contact was modified: build its vCard and upload it. Its phone copy is read first, so an edit made on the phone
        // while this upload runs is told from the one it sends (PhoneCopy, 2.2.10).
        tally.phone = copyToSend(provider, account, rawContactId, nameMode, mapping)
        val vCard = buildVCardFromAndroid(provider, rawContactId, account, tally.phone, uploadGroups.staleGroupRows)
            ?.also { built -> stripInventedName(built, mapping) }
            ?.also { built -> preserveServerDisplayName(built, mapping) }
        if (nothingToSend(provider, account, rawContactId, vCard, tally.phone) || vCard == null) {
            syncResult.stats.numSkippedEntries++
            return
        }
        // Filter verdict on the way up. Deliberately after the local-delete
        // branch above: an upload exclusion means "do not push this contact's
        // content", never "keep a contact on Proton that was deleted on the phone".
        if (filterSession != null && filterSession.applies &&
            filterSession.uploadVerdict(vCard) == me.proton.sync.contacts.filter.RuleAction.EXCLUDE
        ) {
            // Clear DIRTY rather than leaving it set. The conflict-skip path above
            // deliberately leaves it, but a row a rule keeps out for good would
            // rebuild its vCard (full data cursor, photo read, Samsung portrait) on
            // every sync forever. (A row that stays dirty does not stop the
            // follow-up-sync debounce, which compares the dirty set: 2.2.10 keeps
            // edits Proton refuses pending that way, ContactEditRefusals.)
            SyncUtils.clearContactDirtyFlag(provider, account, rawContactId, TAG, onlyIfNotDeleted = true)
            if (mapping == null) {
                // Never uploaded, so no mapping exists, so the orphan sweep below
                // would hard-delete this row now that it is no longer dirty.
                // Remember it, or creating a contact your own rules exclude
                // silently destroys it.
                me.proton.sync.contacts.filter.ContactFilterStore.addKeptLocal(
                    context, parentAccountName, rawContactId
                )
                // The user's own rule holds it now, and the kept set protects it: it is no
                // longer a contact Proton refused, and must not keep the notice alive.
                ContactUploadRefusals.forget(
                    androidx.preference.PreferenceManager.getDefaultSharedPreferences(context),
                    parentAccountName, rawContactId
                )
            }
            syncResult.stats.numSkippedEntries++
            return
        }

        run {
            // Proton's API requires a UID. A new contact keeps ONE uid across attempts, stored on its
            // raw contact: a create that reached Proton although the reply was lost is then recognised
            // by adoptPendingCreates on the next sync instead of being created a second time. A contact
            // Proton already has keeps the UID Proton stores for it, which preserveServerOnlyProperties
            // sets below; minting one here gave it a new UID at every phone-side edit.
            if (vCard.uid == null && mapping == null) {
                vCard.uid = ezvcard.property.Uid(pendingCreateUid(provider, account, parentAccountName, rawContactId, vCard, tally.phone) ?: newContactUid())
            }
            vCard.version = ezvcard.VCardVersion.V4_0

            // Create any missing Proton labels for CATEGORIES
            createMissingLabels(parentAccountName, account, provider, vCard, uploadGroups, tally.phone)

            if (mapping != null) {
                preserveServerOnlyProperties(vCard, parentAccountName, mapping.protonContactId, mapping.serverFn, tally.phone)
                tieGroups(vCard, tally.phone.addressLabels, uploadGroups.labelNames)
            }
            // Deliberately NOT repaired, unlike the backup builder.
            //
            // The two look like the same problem and are not. A repair in the
            // backup renames a property inside a local file; a repair here is PUT
            // straight back to Proton, so a name this app decided it disliked would
            // overwrite the user's server-side data. VCardRepair is also stricter
            // than ez-vcard actually requires, so it would rename properties that
            // would have written perfectly well. Rewriting somebody's contact on
            // the server to make our own upload succeed is not a trade worth
            // making, and the first version of this fix made it.
            //
            // A card that will not serialise is HELD instead: see the
            // IllegalArgumentException catch below, which leaves the dirty flag set
            // so the edit waits rather than being discarded.
            val vCardString = VCardText.of(vCard)
            // Left dirty on purpose when the keys are not usable: the contact tries
            // again on the next sync rather than going up in the clear.
            val cards = contactDecryptor.encryptContactCards(parentAccountName, vCardString)

            if (mapping != null) {
                val response = sendUpdate(provider, account, mapping, cards, tally.phone)
                if (response.isSuccessful) {
                    contactSyncDao.upsert(recordAfterUpload(mapping, rawContactId, vCard, response.body(), tally.phone))
                    // Spares a row deleted or edited again on the phone while this upload ran,
                    // so that change still goes out next sync. The loop works from a snapshot
                    // taken before it started, and it can run for minutes.
                    settleUpload(provider, account, rawContactId, tally.phone)
                    // The edit reached Proton: its earlier failures go, and with them its line in the notice (2.2.10).
                    editReachedProton(parentAccountName, rawContactId, mapping.protonContactId)
                    syncResult.stats.numUpdates++
                    countUpdate(parentAccountName, tally, totalDirty)
                } else {
                    settleUpdateFailure(parentAccountName, syncResult, rawContactId, mapping.protonContactId, response, tally)
                }
            } else {
                // Queue for batch create (max 10 per API call, as Proton's web client batches them)
                pendingCreates.add(Pair(rawContactId, cards))
                if (pendingCreates.size >= 10) {
                    // Copy, then clear, then send: a failure below must not leave these
                    // queued to be sent a second time by the final flush.
                    val batch = pendingCreates.toList()
                    pendingCreates.clear()
                    flushBatchCreate(batch, parentAccountName, provider, account, syncResult, refusedCreates)
                }
            }
        }
    }

    /**
     * Whether raw contact [rawContactId] was deleted on the phone since the upload took its list, minutes ago in a long one
     * (2.2.10): it is marked so by now, or had no row left when its [card] was built ([phone]). Such a card says "Unknown" and
     * nothing else, and through 2.2.9 it went up: Proton's contact was emptied until a later sync deleted it, for good where
     * the user had changed it in web by then and kept that version, and a new one was created under that name. Now nothing is
     * sent, and the deletion goes with the sync Android starts for it, which is no echo of this one ([localUploadSignature]).
     * Nothing goes up either of a contact whose rows the provider did not give ([card] null). Each is left as it is, its flag
     * too, by which an edit waits for that sync; an unread one's was cleared through 2.2.9. Non-suspend, off uploadModifiedContact.
     */
    private fun nothingToSend(provider: ContentProviderClient, account: Account, rawContactId: Long, card: VCard?, phone: PhoneCopy): Boolean {
        val deleted = PhoneCopyStore(provider, account).isDeleted(rawContactId)
        if (card != null && !deleted && !phone.noRows) return false
        // One another app made without any field is no edit to wait for: noted, it had every sync run once more (2.2.11, B-125).
        if (deleted || card == null || phone.rows == null) runNotes?.foundEdited(rawContactId)
        SyncLog.i(TAG, "Not sending raw contact $rawContactId: " + when {
            deleted -> "it was deleted on the phone while this sync worked through its list; the next sync sends the deletion"
            card == null -> "its rows could not be read; its edit waits for the next sync"
            else -> "it holds nothing"
        })
        return true
    }

    /**
     * The phone copy of raw contact [rawContactId] as its upload finds it (PhoneCopyStore.read), with where its name can be
     * ([namesOf]), and noted for the run: whether Proton takes it or not, an edit the user makes after this is one the run has
     * not dealt with ([recordCreateRefusal], [localUploadSignature]; R10-REV-7). Non-suspend, off uploadModifiedContact.
     */
    private fun copyToSend(
        provider: ContentProviderClient, account: Account, rawContactId: Long, nameMode: ContactNameMode, mapping: ContactSyncEntity?
    ): PhoneCopy = PhoneCopyStore(provider, account).read(rawContactId).also {
        it.names = namesOf(nameMode, mapping)
        runNotes?.sending(rawContactId, it.digest)
    }

    /** Where the display name of [mapping]'s contact can be on the phone, for its upload under the name mode [nameMode] (2.2.10, R8E-NAME-MODE-LOSS). */
    private fun namesOf(nameMode: ContactNameMode, mapping: ContactSyncEntity?) = PhoneCopy.Names(
        nicknameMode = nameMode == ContactNameMode.NICKNAME,
        modeOwed = mapping != null && ContactNameReapply.isOwed(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), mapping.accountName, mapping.protonContactId
        ),
        mapping = mapping,
    )

    /**
     * Sends [cards], the edit of [mapping]'s contact, to Proton. Its record notes first what goes out (SentCards, 2.2.10), with
     * what [phone], the copy the edit is built from, shows of Proton's fields once Proton took it. The record its answer makes
     * ([recordAfterUpload]) has no note any more, so one left over is an update whose answer never came ([takeLostAnswers]).
     * Without an answer that says Proton took it, its edit waits ([wholeWithoutAnswer]).
     */
    private suspend fun sendUpdate(
        provider: ContentProviderClient, account: Account, mapping: ContactSyncEntity, cards: List<ContactCard>, phone: PhoneCopy
    ): retrofit2.Response<Map<String, Any>> {
        contactSyncDao.setSentCards(mapping.accountName, mapping.protonContactId, SentCards.noteOf(cards, phone.after, phone.sentLabels))
        var taken = false
        try {
            val answer = apiClient.updateContact(mapping.accountName, mapping.protonContactId, UpdateContactRequest(cards = cards))
            SentCards.loseAnswerIfDebug(mapping.protonContactId)
            taken = answer.isSuccessful
            return answer
        } finally {
            if (!taken) wholeWithoutAnswer(provider, account, mapping, phone)
        }
    }

    /**
     * What a version before 2.2.10 left short in the rows of [mapping]'s contact, whose edit waits as Proton gave no answer to
     * its update, made whole all the same, and the names in its sync record with it (PhoneCopyStore.makeWhole, R10B-REV-5,
     * R11-NO-ANSWER-NAMES), never one without the other for a run that is cancelled. The record is read anew: it has the note of
     * what was sent by now. The run then notes what the rows hold, so that this counts as no edit made meanwhile
     * ([localUploadSignature]).
     */
    private suspend fun wholeWithoutAnswer(provider: ContentProviderClient, account: Account, mapping: ContactSyncEntity, phone: PhoneCopy) {
        val rawContactId = mapping.androidRawContactId?.takeIf { !phone.current } ?: return
        withContext(NonCancellable) {
            try {
                contactSyncDao.getByProtonId(mapping.accountName, mapping.protonContactId)
                    ?.let { record -> PhoneCopyStore(provider, account).makeWhole(rawContactId, phone, record) { contactSyncDao.upsert(it) } }
                    ?.let { runNotes?.sending(rawContactId, it) }
            } catch (e: Exception) {
                // The run reports what the update met, not this.
                SyncLog.w(TAG, "Could not make the copy of raw contact $rawContactId whole after an update without an answer (${e.javaClass.simpleName})")
            }
        }
    }

    /**
     * One more update of a contact reached Proton, of [totalDirty] to send: logged and shown every 50 instead of per contact
     * (saves ~600 lines of noise on a forced full re-sync). Non-suspend, off uploadModifiedContact.
     */
    private fun countUpdate(parentAccountName: String, tally: UploadTally, totalDirty: Int) {
        tally.processedUpdates++
        if (tally.processedUpdates % 50 != 0) return
        SyncLog.i(TAG, "Uploaded ${tally.processedUpdates} contact updates...")
        SyncNotificationHelper.updateProgress(context, parentAccountName, "contacts", "uploading", tally.processedUpdates, totalDirty)
    }

    /**
     * The sync record of [mapping]'s contact once Proton took the update of raw contact [rawContactId], sent as [vCard]
     * (2.2.10; non-suspend, off uploadModifiedContact). It takes Proton's modify time of this update, from its [answer], so the
     * next sync sees the contact unchanged. Proton's card is now the one just sent, so the names follow it instead of the
     * old download: the phone's own display name (PhoneCopy.ownFn of [phone], the copy it was built from), which another of
     * Proton's can stand before (B-100). Its groups are those the answer lists, where the upload named the same
     * ([labelsAfterUpload], B-110). But a name the repair took off on Proton is still in the phone's rows, which this upload
     * left out ([stripInventedName]): that mark stays, and the next sync writes the contact without it
     * (ContactNameRepair.STALE_NAME).
     */
    private fun recordAfterUpload(
        mapping: ContactSyncEntity, rawContactId: Long, vCard: VCard, answer: Map<String, Any>?, phone: PhoneCopy
    ) = ContactSyncEntity(
        accountName = mapping.accountName,
        protonContactId = mapping.protonContactId,
        androidRawContactId = rawContactId,
        lastModified = timeAfterUpdate(mapping, answer),
        syncTag = mapping.syncTag,
        serverFn = phone.ownFn,
        serverHasN = if (hasStructuredName(vCard)) 1 else 0,
        serverGiven = recordedNamePart(vCard, vCard.structuredName?.given),
        serverFamily = recordedNamePart(vCard, vCard.structuredName?.family),
        serverLabels = mapping.serverLabels.takeIf { it == ContactNameRepair.STALE_NAME } ?: labelsAfterUpload(answer) { it == phone.sentLabels }
    )

    /**
     * The time the record of [mapping]'s contact takes once Proton took a phone edit of it ([answer], the update's;
     * ContactRecordTimes.afterUpdate, 2.2.10): Proton's own. An answer without one is logged, as the next sync then downloads
     * the contact once more. Non-suspend, off uploadModifiedContact.
     */
    private fun timeAfterUpdate(mapping: ContactSyncEntity, answer: Map<String, Any>?): Long {
        if (ContactRecordTimes.modifyTimeOf(answer) == null) {
            SyncLog.w(TAG, "Proton's answer to the update of contact ${mapping.protonContactId} gave no modify time; the next sync downloads it again")
        }
        return ContactRecordTimes.afterUpdate(answer, runNotes?.modifyTimeOf(mapping.protonContactId), mapping.lastModified)
    }

    /**
     * The sync record of new contact [protonContactId], which Proton created from raw contact [rawContactId], by its [response]
     * in the create's answer: with Proton's time ([timeAfterCreate]) and the groups it lists for the contact
     * ([labelsAfterUpload]). Of these only whether the cards named any is known here ([withGroups]). Its names come with the
     * next sync's backfill. Non-suspend, off flushBatchCreate.
     */
    private fun recordAfterCreate(
        parentAccountName: String, protonContactId: String, rawContactId: Long, response: Map<*, *>?, withGroups: Boolean
    ) = ContactSyncEntity(
        accountName = parentAccountName,
        protonContactId = protonContactId,
        androidRawContactId = rawContactId,
        lastModified = timeAfterCreate(protonContactId, response),
        serverLabels = labelsAfterUpload(response) { it.isNotEmpty() == withGroups }
    )

    /**
     * The time the record of new contact [protonContactId] takes, from its [response] in the create's answer
     * (ContactRecordTimes.afterCreate, 2.2.10): Proton's own, never the phone's clock, which it was through 2.2.9. Non-suspend,
     * off flushBatchCreate.
     */
    private fun timeAfterCreate(protonContactId: String, response: Map<*, *>?): Long = ContactRecordTimes.afterCreate(response).also {
        if (it == 0L) SyncLog.w(TAG, "Proton's answer to the create of contact $protonContactId gave no time; the next sync downloads it")
    }

    /**
     * An update of the contact [rawContactId] ([protonContactId] on Proton) that Proton answered with a failure ([response]).
     * Until 2.2.0 a refused update did nothing at all: no log, no count, and a sync that reported itself clean. Through
     * 2.2.9 it was logged and counted as skipped, and sent again at every sync for ever while every sync looked healthy.
     * Since 2.2.10 a refusal of the edit itself (ContactEditRefusals.isRefusal) goes to [reportEditNotSent]: the edit stays
     * pending, its first three refusals fail their run, and then the lasting notice names the contact. An answer about the
     * connection or the session fails every run it comes in, with its HTTP status as the reason (B-019), as before, but for a
     * server error Proton goes on giving ([settleServerErrors], 2.2.12); a
     * human verification is one of those now, where it counted as a refusal. A contact Proton no longer has (not found) is
     * no refusal at all ([skipEditOfDeletedContact]). The edit stays on the phone either way: the
     * dirty flag goes only once Proton takes it. The log gets the Code only, never Proton's Error: a refused card write can
     * quote the card, and no log holds contact contents (see recordCreateRefusal); the notice shows the Error. Non-suspend,
     * off uploadModifiedContact.
     */
    private fun settleUpdateFailure(
        parentAccountName: String,
        syncResult: SyncResult,
        rawContactId: Long,
        protonContactId: String,
        response: retrofit2.Response<*>,
        tally: UploadTally
    ) {
        val code = response.code()
        val errorBody = try { response.errorBody()?.string() } catch (_: Exception) { null }
        val error = me.proton.sync.api.ProtonApiError.parse(errorBody)
        val protonCode = error?.first
        val detail = "HTTP $code" + (protonCode?.let { ", Proton code $it" } ?: "")
        if (ContactEditRefusals.isGone(code, protonCode)) {
            skipEditOfDeletedContact(parentAccountName, syncResult, rawContactId, "Proton no longer has contact $protonContactId ($detail)")
            return
        }
        if (ContactReadFailures.isServerError(code)) {
            SyncLog.w(TAG, "Could not update contact $protonContactId on Proton ($detail); it stays pending for the next sync")
            tally.serverErrors[rawContactId] = ContactEditRefusals.ServerError(
                code, "Could not send an edited contact to Proton: HTTP $code", ContactEditRefusals.noticeReason(code, protonCode, error?.second)
            )
            return
        }
        if (!ContactEditRefusals.isRefusal(code, protonCode)) {
            SyncLog.w(TAG, "Could not update contact $protonContactId on Proton ($detail); it stays pending for the next sync")
            syncResult.stats.numIoExceptions++
            // Its HTTP status as the run's reason (B-019), which picks the text shown; not a 401, which the session's own
            // handling answers (its text would ask for a sign-in nothing asks for).
            if (code != 401) {
                SyncUtils.recordSwallowedFailure("contacts", parentAccountName, "Could not send an edited contact to Proton: HTTP $code")
            }
            return
        }
        SyncLog.e(TAG, "Proton refused the update to contact $protonContactId ($detail); the edit stays on the phone and goes again at the next sync")
        reportEditNotSent(parentAccountName, syncResult, rawContactId, code, ContactEditRefusals.noticeReason(code, protonCode, error?.second))
    }

    /**
     * An edit of the contact [rawContactId] that did not reach Proton for a reason of that contact's own
     * (ContactEditRefusals, 2.2.10): Proton refused it ([httpCode], its status), or it could not be prepared on the phone
     * ([httpCode] null; [cause] what went wrong, which the reason recorded then names where it is the network's). It stays
     * pending: the dirty flag is left as it is, so the phone keeps the user's version and sends it again at every sync. The
     * run fails with the reason on the first three failures only; from the third on the lasting notice names the contact
     * with [noticeReason] (settleEditRefusals), and later failures are only logged. Non-suspend, off the suspend functions
     * that call it, for the ART limits.
     */
    private fun reportEditNotSent(
        parentAccountName: String,
        syncResult: SyncResult,
        rawContactId: Long,
        httpCode: Int?,
        noticeReason: String?,
        cause: Throwable? = null
    ) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val refusals = ContactEditRefusals.recordRefusal(prefs, parentAccountName, rawContactId, noticeReason)
        if (ContactEditRefusals.failsRun(refusals)) {
            syncResult.stats.numIoExceptions++
            SyncUtils.recordSwallowedFailure("contacts", parentAccountName, ContactEditRefusals.reason(httpCode), cause)
        } else {
            syncResult.stats.numSkippedEntries++
            SyncLog.w(
                TAG,
                "The edit of contact $rawContactId did not reach Proton $refusals times; it stays pending, and no longer " +
                    "fails the sync after ${ContactEditRefusals.MAX_REPORTED_REFUSALS} (the notice names it)"
            )
        }
    }

    /**
     * After the upload's loop: the edits that failed this run for a reason the phone did not expect ([failed]: raw contact
     * id and exception, in the order they failed), counted by B-017's rule (ContactUploadRefusals.countsLocalFailures,
     * 2.2.10, the review of the refused edits). One such edit counts like a refused update ([reportEditNotSent]): an edit
     * whose upload never prepares fails three syncs, then the lasting notice names it. Two or more fail the run without a
     * strike, every time: one fault of the app or of the keys that breaks every edit (an answer the app can no longer
     * read, a key ring that does not sign) would otherwise give every pending edit up to the notice after three runs, and
     * every later sync would report success. Either way each edit stays pending. Non-suspend, off the upload loop.
     */
    private fun settleUnexpectedEdits(parentAccountName: String, syncResult: SyncResult, failed: List<Pair<Long, Exception>>) {
        val byContact = failed.distinctBy { it.first }
        if (byContact.isEmpty()) return
        if (ContactUploadRefusals.countsLocalFailures(byContact.size)) {
            val (rawContactId, e) = byContact.single()
            reportEditNotSent(parentAccountName, syncResult, rawContactId, null, localEditReason(), e)
            return
        }
        SyncLog.w(
            TAG,
            "${byContact.size} edited contacts could not be sent for a reason this phone did not expect; they stay pending, " +
                "and the sync fails without counting them toward the notice"
        )
        syncResult.stats.numIoExceptions += byContact.size
        SyncUtils.recordSwallowedFailure("contacts", parentAccountName, ContactEditRefusals.reason(null), byContact.first().second)
    }

    /**
     * After the upload's loop: the edits Proton answered with a server error, to the read of its copy or to the update, fail
     * the run with that answer, as before, but for those it goes on giving one for (ContactEditRefusals.settleServerErrors,
     * 2.2.12), which the lasting notice names. Each stays pending and goes again at every sync. Non-suspend, off the upload loop.
     */
    private fun settleServerErrors(parentAccountName: String, syncResult: SyncResult, tally: UploadTally) {
        val failing = ContactEditRefusals.settleServerErrors(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName, tally.serverErrors,
            ContactReadFailures.Asked(tally.serverErrors.size + tally.processedUpdates, runNotes?.listedCount ?: 0), System.currentTimeMillis()
        )
        syncResult.stats.numSkippedEntries += tally.serverErrors.size
        if (failing == null) return
        syncResult.stats.numIoExceptions++
        SyncUtils.recordSwallowedFailure("contacts", parentAccountName, failing.reason, failing.cause)
    }

    /**
     * A contact whose card the account's keys could not sign or encrypt this run ([e], ContactDecryptor
     * .EncryptionUnavailable): it is never sent unencrypted, and never dropped, as the loop has kept it since that
     * exception was made fatal. Through 2.2.9 that was all: a log line, and a run that reported success at every sync for
     * as long as the keys failed (2.2.10, the review of the refused edits). An edit of a contact Proton has ([mapped]) is
     * now one the phone did not expect, counted once the loop is done ([UploadTally.unexpectedEdits],
     * [settleUnexpectedEdits]); a new contact fails the run with no strike, since the keys are the account's and a strike
     * gives a new contact up after three (ContactUploadRefusals). Non-suspend, off the upload loop.
     */
    private fun holdUnencryptable(
        e: Exception,
        parentAccountName: String,
        syncResult: SyncResult,
        rawContactId: Long,
        mapped: Boolean,
        tally: UploadTally
    ) {
        SyncLog.w(TAG, "Holding contact $rawContactId for a later sync: ${e.message} (${e.cause?.javaClass?.simpleName})")
        if (mapped) {
            tally.unexpectedEdits += rawContactId to e
        } else {
            syncResult.stats.numIoExceptions++
            SyncUtils.recordSwallowedFailure("contacts", parentAccountName, "Could not send a new contact to Proton", e)
        }
        syncResult.stats.numSkippedEntries++
    }

    /**
     * A contact's upload that threw [e] in the upload's loop (uploadDirtyContacts), none of the exceptions it catches
     * apart: [deleted] for a deletion, [mapped] for a contact Proton has. Settled here, off that suspend function, since
     * 2.2.10 (the ART limits). Whatever happened, the contact stays pending:
     *  - A deletion that could not be sent (a dropped connection or a timeout throws out of the API call) is retried next
     *    sync, as the calendar does. Clearing the flag here lost it: the contact was gone from the phone, still on Proton,
     *    and the tombstone was invisible to every later upload. The run says so when the network is why, with the
     *    network's text (2.2.0, reportDeletionNotSent).
     *  - A new contact or an edit that the connection or the device did not carry (ContactUploadRefusals.isPassingThrow:
     *    the update's PUT, the read of Proton's copy, the contacts provider) counts no strike and fails the run with its
     *    cause, as a batch of new contacts does. Clearing the flag lost an edit: later syncs took the contact for
     *    unchanged. Until 2.2.10 a new contact failed no run this way, and an edit only for a network cause.
     *  - A new contact that failed otherwise counts a strike ([recordCreateRefusal]): clearing its flag handed it to the
     *    orphan sweep, which deleted the only copy on the next sync.
     *  - An edit of a contact Proton has that failed for a reason the phone did not expect cleared its dirty flag through
     *    2.2.9: the edit was never sent again, and the next change on Proton replaced it on the phone, with a log line
     *    only. It is counted once the loop is done now, by B-017's rule ([settleUnexpectedEdits]), so the user hears of it
     *    and nothing is lost.
     * Non-suspend.
     */
    private fun contactUploadThrew(
        e: Exception,
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        rawContactId: Long,
        deleted: Int,
        mapped: Boolean,
        refusedCreates: MutableList<Pair<Long, String>>,
        tally: UploadTally
    ) {
        if (deleted == 1) {
            SyncLog.e(TAG, "Failed to send the deletion of contact $rawContactId; retrying next sync", e)
            reportDeletionNotSent(parentAccountName, syncResult, rawContactId, null, e)
        } else if (ContactUploadRefusals.isPassingThrow(e)) {
            SyncLog.w(TAG, "Could not send contact $rawContactId to Proton (${e.javaClass.simpleName}); it stays pending for the next sync")
            syncResult.stats.numIoExceptions++
            SyncUtils.recordSwallowedFailure(
                "contacts", parentAccountName,
                if (mapped) "Could not send an edited contact to Proton" else "Could not send a new contact to Proton", e
            )
        } else if (!mapped) {
            SyncLog.e(TAG, "Failed to prepare new contact $rawContactId for Proton", e)
            recordCreateRefusal(
                provider, account, parentAccountName, rawContactId, e.javaClass.simpleName,
                context.getString(me.proton.sync.R.string.notification_contacts_rejected_local_reason),
                refusedCreates
            )
        } else {
            SyncLog.e(TAG, "Failed to send the edit of contact $rawContactId; it stays pending", e)
            tally.unexpectedEdits += rawContactId to e
        }
        syncResult.stats.numSkippedEntries++
    }

    /**
     * The edit of [rawContactId] reached Proton ([protonContactId] there): its failures and its line in the notice go
     * (ContactEditRefusals), and with them the "Keep mine" it was sent for, if it was (R10-REV-8; [routeHeader]).
     */
    private fun editReachedProton(parentAccountName: String, rawContactId: Long, protonContactId: String) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        ContactEditRefusals.forget(prefs, parentAccountName, rawContactId)
        ConflictResolutionReceiver.clearDecisions(prefs, parentAccountName, listOf(protonContactId))
    }

    /**
     * An edit held because Proton's copy of the contact could not be read ([e]): the upload needs it for the KEY, X-PM-*
     * and UID only that copy has, so the edit waits rather than going up without them. A failure about the connection or
     * the session is an I/O error, which the sync reports, with its HTTP status as the reason (B-019), and retries, but for a
     * server error Proton goes on giving for the contact ([settleServerErrors], 2.2.12).
     * Anything else (Proton refused the read, or its copy holds no readable card) was counted as skipped through 2.2.9,
     * and the edit waited at every sync for ever with nothing said; since 2.2.10 it counts like a refused update
     * ([reportEditNotSent]), with Proton's own error as the notice's line where it gave one. A read answered not found is
     * a contact Proton no longer has, no refusal ([skipEditOfDeletedContact]), and a copy changed on Proton while this run
     * worked is a collision the next sync asks about ([listedCopy]): no failure and no strike. Non-suspend, off the upload loop.
     */
    private fun holdEditOfUnreadableCopy(e: ServerCardUnavailable, parentAccountName: String, syncResult: SyncResult, rawContactId: Long, tally: UploadTally) {
        if (e.gone) {
            skipEditOfDeletedContact(parentAccountName, syncResult, rawContactId, e.message)
            return
        }
        if (e.newer) {
            SyncLog.i(TAG, "${e.message}: the edit of contact $rawContactId waits for the next sync, which asks which to keep")
            runNotes?.foundEdited(rawContactId)
            syncResult.stats.numSkippedEntries++
            return
        }
        SyncLog.w(TAG, "Holding contact $rawContactId for a later sync: ${e.message}")
        if (e.httpCode != null && ContactReadFailures.isServerError(e.httpCode)) {
            tally.serverErrors[rawContactId] = ContactEditRefusals.ServerError(
                e.httpCode, e.message.orEmpty(), ContactEditRefusals.noticeReason(e.httpCode, e.protonCode, e.protonError), e
            )
            return
        }
        if (e.transient) {
            syncResult.stats.numIoExceptions++
            if (e.httpCode != 401) {
                SyncUtils.recordSwallowedFailure("contacts", parentAccountName, e.message, e)
            }
        } else {
            reportEditNotSent(
                parentAccountName, syncResult, rawContactId, e.httpCode,
                e.httpCode?.let { ContactEditRefusals.noticeReason(it, e.protonCode, e.protonError) } ?: localEditReason()
            )
        }
    }

    /**
     * An edit of a contact Proton no longer has (2.2.10, review finding R2-CNP-3 of the round-2 merge): the read of its copy
     * or its update answered not found (ContactEditRefusals.isGone; [what] says which, for the log). No refusal of the
     * edit: the first 2.2.10 round counted it as one, so while the question about a large deletion on Proton waited every
     * sync failed with "Proton did not save a contact edited on this phone", and the lasting notice said Proton still had
     * the earlier version, of a contact Proton no longer has at all. Skipped as through 2.2.9: no strike, no failed run,
     * and a count it met before Proton deleted it goes, with its line in that notice. The edit stays pending on the phone,
     * and the deletion on Proton is the deletion rules' (the question, Keep on phone, a removal that failed, B-018).
     * Non-suspend.
     */
    private fun skipEditOfDeletedContact(parentAccountName: String, syncResult: SyncResult, rawContactId: Long, what: String?) {
        SyncLog.i(TAG, "$what: the edit of contact $rawContactId is not sent, and waits for the deletion on Proton to be applied or answered")
        ContactEditRefusals.forget(androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName, rawContactId)
        syncResult.stats.numSkippedEntries++
    }

    /** The notice's line for an edit that could not be prepared on the phone (the refused new contacts' own text). */
    private fun localEditReason(): String =
        context.getString(me.proton.sync.R.string.notification_contacts_rejected_local_reason)

    /**
     * After the upload's loop (ContactEditRefusals, 2.2.10): the failures of edits no longer pending go, then the lasting
     * notice of the edits that failed for good is settled from what is left. Pending: a live raw contact among this run's
     * dirty ones ([dirtyContacts]); one that is not was deleted, or its edit was settled otherwise (Proton's version taken
     * in a two-sided edit), and its count must not go on to a row a cleared contacts storage gives the same id. Then the
     * notice is posted when one joined since an upload last settled it, naming each contact with its line as the refused
     * new contacts' notice names them, brought up to date while still shown when one left, and withdrawn once none is
     * left (ContactDeletionFailures.noticeOf). What it names is kept at the end, so an upload that stopped between a third
     * failure and this step leaves the next one to post it. Names appear in the notification only, never in the log.
     */
    private fun settleEditRefusals(parentAccountName: String, provider: ContentProviderClient, dirtyContacts: List<DirtyContact>) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val pending = HashSet<Long>()
        for (dc in dirtyContacts) if (dc.deleted == 0) pending.add(dc.rawContactId)
        ContactEditRefusals.retain(prefs, parentAccountName) { it in pending }
        val now = ContactEditRefusals.refusedForGood(prefs, parentAccountName)
        val notice = ContactEditRefusals.notice(ContactEditRefusals.noticedIds(prefs, parentAccountName), now) {
            SyncNotificationHelper.isContactEditsRefusedShown(context, parentAccountName)
        }
        if (notice == ContactDeletionFailures.Notice.CANCEL) {
            SyncNotificationHelper.cancelContactEditsRefused(context, parentAccountName)
        } else if (notice == ContactDeletionFailures.Notice.POST) {
            val lines = ContactEditRefusals.reasonsOf(prefs, parentAccountName)
            SyncNotificationHelper.notifyContactEditsRefused(
                context, parentAccountName, now.sorted().map { displayNameOf(provider, it) to lines[it] }
            )
        }
        ContactEditRefusals.rememberNoticed(prefs, parentAccountName, now)
    }

    /**
     * Make on Proton the label of each group in [vCard]'s CATEGORIES that Proton does not have yet ([existingLabelNames]):
     * a group made on the phone reaches Proton with the first contact uploaded in it. Since 2.2.10 the group is linked to
     * the label at once by the id in Proton's answer (ContactGroupRows.linkMadeOnPhone, B-111), and the log names the
     * label by its id, never the group's name. A plan without contact groups refuses the first one with HTTP 401 Code
     * 2027 ([UploadGroups.labelsRefused]): no other is asked for in that sync, and the session is not refreshed for it
     * (UnauthorizedCodes, 2.2.10). [phone] keeps the label ids of the groups [vCard] names, of those Proton has then
     * ([labelsAfterUpload]).
     */
    private suspend fun createMissingLabels(
        parentAccountName: String,
        account: Account,
        provider: ContentProviderClient,
        vCard: VCard,
        groups: UploadGroups,
        phone: PhoneCopy
    ) {
        val existingLabelNames = groups.labelNames
        if (vCard.categories?.values.orEmpty().any { it in groups.unsure })
            throw ServerCardUnavailable("Proton's contact groups could not be read", transient = true)
        for (catName in vCard.categories?.values.orEmpty()) {
            if (catName in existingLabelNames || groups.labelsRefused) continue
            try {
                val resp = apiClient.createContactLabel(
                    parentAccountName,
                    CreateLabelRequest(name = catName, color = me.proton.sync.calendar.ProtonColors.ACCENT_HEX.random())
                )
                if (resp.isSuccessful) {
                    val labelId = (resp.body()?.get("Label") as? Map<*, *>)?.get("ID") as? String
                    existingLabelNames[catName] = labelId.orEmpty()
                    val linked = labelId != null && try {
                        ContactGroupRows.linkMadeOnPhone(provider, account, catName, labelId)
                    } catch (e: Exception) {
                        false
                    }
                    SyncLog.i(
                        TAG,
                        "Created Proton contact group ${labelId ?: "(no id in the answer)"} for a group made on this phone" +
                            if (linked) "" else "; linked by its name at the next sync"
                    )
                } else {
                    val body = try { resp.errorBody()?.string() } catch (_: Exception) { null }
                    if (ProtonApiError.parse(body)?.first == UnauthorizedCodes.CANNOT_EDIT_CONTACT_GROUPS) {
                        groups.labelsRefused = true
                        SyncLog.i(TAG, "Proton offers no contact groups on this account's plan (Code 2027): groups made on " +
                            "this phone stay on it, and this sync asks for no other")
                    } else {
                        SyncLog.w(TAG, "Failed to create a contact group: HTTP ${resp.code()}${ProtonApiError.describe(body, withError = false)}")
                        // A passing failure: the contact waits for the next sync, as it would reach Proton without its group, and
                        // nothing asked for that again (2.2.11, B-125). One Proton refuses for good goes up without it, as before.
                        if (ContactUploadRefusals.isTransient(resp.code(), ProtonApiError.parse(body)?.first)) throw groupNotMade(resp.code())
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: ServerCardUnavailable) {
                throw e
            } catch (e: java.io.IOException) {
                SyncLog.w(TAG, "Error creating a contact group: ${e.javaClass.simpleName}")
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "Error creating a contact group: ${e.javaClass.simpleName}")
            }
        }
        phone.sentLabels = vCard.categories?.values.orEmpty().mapNotNullTo(HashSet()) { existingLabelNames[it] }
    }

    /** What the header-phase filter verdict decided for one contact. */
    private enum class HeaderFilterStep {
        /** Handled entirely by the verdict; the caller moves to the next contact. */
        CONSUMED,

        /** The recorded verdict still holds. */
        FRESH,

        /** The rules moved on since the verdict was recorded, so this contact is judged again. */
        STALE,
    }

    /** The counts the header pass reports, kept in one place so the per-contact helper can raise them. */
    internal class HeaderTally {
        var skipped = 0
        var conflicts = 0

        /** Contacts looked at again for their groups (B-110, [contactsWithGroupDrift]). */
        var regrouped = 0

        /**
         * Contacts looked at again because their record is ahead of Proton's time (ContactRecordTimes.aheadOfProton, 2.2.10),
         * by Proton id, each with whether that is all they are fetched for.
         */
        val aheadOfProton = HashMap<String, Boolean>()

        /**
         * The contacts counted in [conflicts], by Proton id: changed on both sides and left so, waiting for the user, their
         * prompt posted again by this run or held back by a "Skip" ([routeHeader]).
         */
        val inConflict = HashSet<String>()

        /** Those changed on both sides whose "Keep mine" this run applies: the answer stays stored until Proton took it (R10-REV-8). */
        val answered = HashSet<String>()
    }

    /**
     * What this run keeps for its later steps ([ContactsRunNotes], 2.2.10), null until its header pass ([planHeaders]) is
     * through and once the run is done (doPerformSync). Kept here and not in a local of the suspend functions, which would
     * carry it across every suspension point (the ART limits), as CalendarSyncAdapter keeps its run's state; one sync at a
     * time (allowParallelSyncs = false).
     */
    @Volatile
    private var runNotes: ContactsRunNotes? = null

    /**
     * Apply the contact filter rules to one header, before anything is fetched or decrypted.
     *
     * @return CONSUMED when this contact needs nothing further, otherwise whether the recorded verdict is
     *         still fresh or has gone stale and the contact must be judged again from its card.
     */
    private suspend fun judgeHeaderFilter(
        parentAccountName: String,
        contactMeta: ContactMeta,
        existing: me.proton.sync.db.entities.ContactSyncEntity?,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
        /** The phone row holds an edit Proton has not had yet: DIRTY in this sync's snapshot (B-107). */
        localEditPending: Boolean
    ): HeaderFilterStep {
        val metaLabelIds = contactMeta.labelIds ?: emptyList()
        // Header phase: filter verdict from the header alone, before anything is fetched or decrypted.
        // Most rules (groups, display name, size, timestamps) resolve here, which is what keeps
        // a filtered account from decrypting every contact on every sync.
        val headerVerdict = filterSession?.headerVerdict(
            protonId = contactMeta.id,
            displayName = contactMeta.name,
            uid = contactMeta.uid,
            sizeBytes = contactMeta.size.toLong(),
            createTime = contactMeta.createTime,
            modifyTime = contactMeta.modifyTime,
            labelIds = metaLabelIds,
        )

        // Exclusion is applied ONLY to contacts with no local row yet. A contact already on the
        // phone is left completely alone here: removing it is a separate, confirmed step, and
        // doing it from this loop would race the orphan sweep further down, which deletes any
        // live raw contact whose mapping has no android id. Nothing in this block can delete.
        var filterStale = false
        if (filterSession != null && filterSession.applies) {
            filterStale = filterSession.isStale(
                existing?.syncTag, metaLabelIds, contactMeta.name, contactMeta.size.toLong()
            )
            val hasLocalRow = existing?.androidRawContactId != null
            val kept = filterSession.isKept(contactMeta.id)
            // A rules edit leaves every verdict stale. Where the header alone settles SYNC and only the rules moved
            // (FilterTag.staleOnlyByRules), the phone row is as current as before, so the verdict is recorded here
            // instead of fetching, decrypting and rewriting the contact: a Decided verdict cannot change with the card
            // (FilterEvaluator). Through 2.2.7 every rules save rewrote the whole address book once (B-107). Returns at
            // once, because the branches below read the old tag.
            if (filterStale && existing != null && hasLocalRow &&
                headerVerdict is me.proton.sync.contacts.filter.FilterEvaluator.Verdict.Decided &&
                headerVerdict.action == me.proton.sync.contacts.filter.RuleAction.SYNC &&
                me.proton.sync.contacts.filter.FilterTag.staleOnlyByRules(
                    existing.syncTag,
                    filterSession.inputsHash(metaLabelIds, contactMeta.name, contactMeta.size.toLong())
                )
            ) {
                contactSyncDao.setSyncTag(
                    parentAccountName, contactMeta.id,
                    filterSession.tagFor(
                        me.proton.sync.contacts.filter.RuleAction.SYNC,
                        metaLabelIds, contactMeta.name, contactMeta.size.toLong()
                    )
                )
                return HeaderFilterStep.FRESH
            }
            // Recorded even when the contact is one the user chose to keep. The sweep at the
            // end prunes the guard's sets by asking which contacts the rules still exclude, and
            // a kept contact that answered "no" there had its keep thrown away. With or without a
            // phone row (B-107): a kept contact stays kept when its row goes.
            if (kept) {
                val cachedVerdict = me.proton.sync.contacts.filter.FilterTag.verdictOf(existing?.syncTag)
                val excludedNow =
                    (!filterStale && cachedVerdict == me.proton.sync.contacts.filter.RuleAction.EXCLUDE) ||
                        (headerVerdict is me.proton.sync.contacts.filter.FilterEvaluator.Verdict.Decided &&
                            headerVerdict.action == me.proton.sync.contacts.filter.RuleAction.EXCLUDE)
                if (excludedNow) filterSession.recordStillExcluded(contactMeta.id)
            }
            if (hasLocalRow && !kept) {
                // Excluded but already on the phone. Nothing is removed here: the id is
                // collected and the user is asked once the whole pass has run, so the prompt
                // can state a real total rather than growing as the sync proceeds.
                val cachedVerdict = me.proton.sync.contacts.filter.FilterTag.verdictOf(existing?.syncTag)
                val excludedNow =
                    (!filterStale && cachedVerdict == me.proton.sync.contacts.filter.RuleAction.EXCLUDE) ||
                        (headerVerdict is me.proton.sync.contacts.filter.FilterEvaluator.Verdict.Decided &&
                            headerVerdict.action == me.proton.sync.contacts.filter.RuleAction.EXCLUDE)
                if (excludedNow) {
                    filterSession.recordPendingRemoval(contactMeta.id, contactMeta.name)
                    // The verdict alone, and the rest of its record as it is. This contact is being held for a
                    // prompt, not downloaded, so recording Proton's time would mark an edit as applied that
                    // never reached the phone: answer "keep on phone" and the change made on Proton in the
                    // meantime was gone for good. The same for its groups (R10-REV-5): written as a whole row
                    // through 2.2.9 without that column, a hold took Proton's groups, or the mark that its name
                    // is owed to the phone, for taken; after "keep on phone" the phone never got them, and its
                    // next edit took the contact out of the group on Proton.
                    contactSyncDao.setSyncTag(
                        parentAccountName, contactMeta.id,
                        filterSession.tagFor(
                            me.proton.sync.contacts.filter.RuleAction.EXCLUDE,
                            metaLabelIds, contactMeta.name, contactMeta.size.toLong()
                        )
                    )
                    // A held contact with a phone edit Proton has not had yet goes on to routeHeader, as any
                    // edited contact does (B-107). Proton's copy may have moved during the hold (a hold keeps the
                    // old modify time); consumed here, it skipped the conflict check and the upload replaced that
                    // change unchecked. The verdict is fresh now, so routeHeader fetches nothing unless Proton's
                    // copy moved (then the conflict check holds the upload) or the name mode asks, and the card
                    // phase holds it again without writing.
                    return if (localEditPending) HeaderFilterStep.FRESH else HeaderFilterStep.CONSUMED
                }
                // Undecidable from the header: fall through and fetch, the card phase decides.
            }
            // Never for a kept contact (B-107): "Keep on phone" outlives the phone row, which a Remote-to-Local
            // resync, contacts switched off and on, or a backup import takes away. A kept contact with no row
            // goes on to routeHeader, which fetches it, and the card phase writes it.
            if (!hasLocalRow && !kept) {
                val cachedVerdict = me.proton.sync.contacts.filter.FilterTag.verdictOf(existing?.syncTag)
                if (me.proton.sync.contacts.filter.FilterTag.cachedExclusionStands(
                        cachedVerdict, filterStale, existing?.lastModified, contactMeta.modifyTime
                    )
                ) {
                    // Settled on an earlier sync and nothing has changed since, Proton's copy included
                    // (B-107): no fetch, no decryption, no write.
                    filterSession.countCachedExclusion()
                    return HeaderFilterStep.CONSUMED
                }
                if (headerVerdict is me.proton.sync.contacts.filter.FilterEvaluator.Verdict.Decided &&
                    headerVerdict.action == me.proton.sync.contacts.filter.RuleAction.EXCLUDE
                ) {
                    contactSyncDao.upsert(
                        me.proton.sync.db.entities.ContactSyncEntity(
                            accountName = parentAccountName,
                            protonContactId = contactMeta.id,
                            androidRawContactId = null,
                            lastModified = contactMeta.modifyTime,
                            syncTag = filterSession.tagFor(
                                me.proton.sync.contacts.filter.RuleAction.EXCLUDE,
                                metaLabelIds, contactMeta.name, contactMeta.size.toLong()
                            ),
                            // Carried across: an upsert replaces the whole row, so a column not
                            // restated here would be silently dropped.
                            serverFn = existing?.serverFn,
                            serverHasN = existing?.serverHasN,
                            serverGiven = existing?.serverGiven,
                            serverFamily = existing?.serverFamily,
                        )
                    )
                    filterSession.countAppliedExclusion()
            return HeaderFilterStep.CONSUMED
                }
            }
        }
        return if (filterStale) HeaderFilterStep.STALE else HeaderFilterStep.FRESH
    }

    /**
     * Route one header: hold, re-judge, unchanged, backfill, conflict or fetch.
     *
     * Deliberately not suspend, so the loop keeps the suspension points it had. The collections are the
     * caller's own and are added to here; passing copies would drop everything this decides, including the
     * conflict ids the later phases depend on.
     */
    internal fun routeHeader(
        parentAccountName: String,
        provider: ContentProviderClient,
        contactMeta: ContactMeta,
        existing: me.proton.sync.db.entities.ContactSyncEntity?,
        dirtyRawContactIds: Set<Long>,
        downloadHolds: Map<String, ContactDownloadHolds.Hold>,
        filterStale: Boolean,
        nameModeReapply: Boolean,
        /** Proton lists other groups for this contact than the phone shows (B-110): rewritten, as a re-judge is. */
        groupsDrifted: Boolean,
        toFetch: MutableList<ContactMeta>,
        backfillOnly: MutableSet<String>,
        rejudgeNoWrite: MutableSet<String>,
        conflictUseRemote: MutableList<ContactMeta>,
        activeConflictIds: MutableSet<String>,
        tally: HeaderTally
    ) {
        if (ContactDownloadHolds.skips(
                downloadHolds[contactMeta.id], contactMeta.modifyTime,
                hasLocalRow = existing?.androidRawContactId != null,
                localEditPending = existing?.androidRawContactId?.let { it in dirtyRawContactIds } == true,
            )
        ) {
            // Proton's copy is newer than the phone's. An edit made while this sync runs would miss the
            // dirty snapshot above and go up unchecked, replacing it; held back, it meets the conflict
            // check next sync.
            if (downloadHolds[contactMeta.id]?.onPhone == true) activeConflictIds += contactMeta.id
            tally.skipped++
            return
        }

        // A mapping with no local row is a contact Proton still has and this phone does not.
        // It must be fetched whatever its modify time says, because "unchanged since the last
        // sync" is an answer about the server, and the thing that changed is here.
        //
        // Without this, switching contact filtering back off never returns the contacts it
        // excluded: their mappings survive with a null android id, nothing on Proton moves, so
        // every later sync skips them and they stay missing until a full resync. The same trap
        // catches any local row lost some other way.
        val missingLocally = existing != null && existing.androidRawContactId == null

        // A name-mode change only alters contacts Proton has no structured name for, so the
        // re-apply pass is scoped to those rather than rewriting the whole address book.
        // serverHasN is null on rows that predate the column; those are re-read once by the
        // backfill below, which decrypts but writes nothing to the phone.
        // Group drift is a "look again" too (B-110): Proton does not move a contact's ModifyTime when it joins or leaves
        // a group, so the unchanged check below would keep the phone's old groups for good.
        //
        // And so is a record ahead of Proton's time, which an upload up to 2.2.9 took from a phone clock running ahead
        // (ContactRecordTimes, 2.2.10): the unchanged check below reads it as current whatever Proton changed since. Not
        // with an unsent edit on the phone: its upload records Proton's time. Fetched for that alone, it is written only
        // when Proton has something the phone lacks (lookAgain).
        val recordAhead = existing?.androidRawContactId != null && existing.androidRawContactId !in dirtyRawContactIds &&
            ContactRecordTimes.aheadOfProton(existing.lastModified, contactMeta.modifyTime)
        val rewritten = (nameModeReapply && existing?.serverHasN != 1) || groupsDrifted
        if (recordAhead) tally.aheadOfProton[contactMeta.id] = !filterStale && !rewritten
        if (groupsDrifted) tally.regrouped++
        val nameModeStale = rewritten || recordAhead
        // Two generations of this bookkeeping, and both have to be able to fill themselves
        // in. The second clause is the one that is easy to miss: schema 10 added the given and
        // family columns, but every row already carried serverHasN from schema 9, so a trigger
        // that only asked "is serverHasN null" would never fire again and the new columns would
        // stay null for the life of the install, leaving preserveServerDisplayName permanently
        // inert on exactly the contacts it exists for.
        val needsServerNameBackfill = existing != null && (
            existing.serverHasN == null ||
                (existing.serverHasN == 1 &&
                    existing.serverGiven == null && existing.serverFamily == null)
            )
        // A stale verdict has to be re-decided, so it must not be short-circuited by the
        // unchanged check below. Without this a rules change would re-evaluate nothing,
        // because a contact whose modify time has not moved is otherwise skipped outright.
        //
        // The name backfill is deliberately NOT one of these conditions. It is bookkeeping, and
        // treating it as a reason to re-examine the contact sent every locally edited row into
        // the conflict branch below: after the upgrade every mapping has a null serverHasN, so
        // a contact that was merely dirty, with nothing changed on Proton, raised a conflict
        // notification saying it had been modified in both places, and uploadDirtyContacts then
        // refused to send it while the conflict was outstanding. The edit stopped travelling
        // and the notification came back every sync.
        // Re-judging is not a conflict. filterStale and nameModeStale mean "look at this
        // contact again", and routing it to the conflict branch told the user it had been
        // changed in both places when the server copy had not moved, then withheld its upload.
        val serverUnchanged = existing != null && existing.lastModified >= contactMeta.modifyTime
        if (ContactDownloadHolds.isOver(downloadHolds[contactMeta.id], serverUnchanged && !missingLocally)) {
            ContactDownloadHolds.release(
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), parentAccountName, contactMeta.id
            )
        }
        if (serverUnchanged && !missingLocally && (filterStale || nameModeStale)) {
            // Re-judging needs the card, and taking this branch ahead of the conflict branch is
            // what stops a rules edit raising a false "changed in both places". But the card
            // phase writes what it fetches, and the server copy has NOT moved, so applying it
            // to a row holding an unsent local edit would overwrite that edit with older
            // content and call it a download. A rules edit touches every contact at once, so
            // this would have quietly reverted every pending change in the address book.
            // Judged, then, but not written: the upload still carries the edit to Proton.
            if (existing?.androidRawContactId != null &&
                existing.androidRawContactId in dirtyRawContactIds
            ) {
                rejudgeNoWrite.add(contactMeta.id)
            }
            toFetch.add(contactMeta)
        } else if (!filterStale && !missingLocally && !nameModeStale && serverUnchanged) {
            if (needsServerNameBackfill) {
                // Fetched only to learn what the card says. Decrypted and recorded, but
                // deliberately not written to the phone: rewriting every contact's rows once
                // per upgrade is how a provider that re-dirties sync-adapter writes turns a
                // bookkeeping pass into an upload of the whole address book.
                backfillOnly.add(contactMeta.id)
                toFetch.add(contactMeta)
            } else {
                tally.skipped++
            }
        } else if (existing?.androidRawContactId != null &&
            existing.androidRawContactId in dirtyRawContactIds) {
            // Changed on both sides: has the user answered already?
            when (answerTo(parentAccountName, contactMeta, existing.androidRawContactId, provider)) {
                ConflictResolutionReceiver.DECISION_LOCAL -> {
                    // User chose local: no download, and the upload pushes the phone's version. The answer stays stored
                    // until Proton took that version (editReachedProton) or the contact's deletion (uploadLocalDeletion):
                    // through 2.2.9 it was used up here, so an upload that did not go through in this run left nothing of
                    // it, and every following sync asked the same question again (R10-REV-8).
                    SyncLog.i(TAG, "Conflict resolved (local wins): ${contactMeta.id}")
                    activeConflictIds -= contactMeta.id
                    tally.answered += contactMeta.id
                }
                ConflictResolutionReceiver.DECISION_REMOTE -> {
                    // User chose remote — download server version, clear dirty flag
                    SyncLog.i(TAG, "Conflict resolved (remote wins): ${contactMeta.id}")
                    ConflictResolutionReceiver.clearDecision(context, parentAccountName, contactMeta.id)
                    conflictUseRemote.add(contactMeta)
                }
                ConflictResolutionReceiver.DECISION_SKIP -> {
                    // User chose skip — keep decision stored, don't re-notify
                    SyncLog.i(TAG, "Conflict skipped by user: ${contactMeta.id}")
                    activeConflictIds.add(contactMeta.id)
                    tally.conflicts++
                    tally.inConflict += contactMeta.id
                }
                else -> {
                    // No decision yet — show notification and skip for now
                    activeConflictIds.add(contactMeta.id)
                    tally.conflicts++
                    tally.inConflict += contactMeta.id
                    showConflictNotification(contactMeta, parentAccountName, existing.androidRawContactId, provider)
                }
            }
        } else {
            toFetch.add(contactMeta)
        }
    }

    /**
     * The user's answer about contact [contactMeta], changed on both sides, or null while there is none. A "Keep mine" given
     * about an older version of Proton's than the one listed now is none (ConflictResolutionReceiver.answerAbout): the
     * contact changed on Proton again since, before the phone's version got there, and the user is asked about that change.
     * Nor is a "Use Proton's" given about another version of the phone's than raw contact [rawContactId] holds now: that edit
     * was made after the prompt asked, and is not dropped unasked (R10B-REV-6).
     */
    private fun answerTo(parentAccountName: String, contactMeta: ContactMeta, rawContactId: Long, provider: ContentProviderClient): String? {
        val stored = ConflictResolutionReceiver.getDecision(context, parentAccountName, contactMeta.id) ?: return null
        val answer = ConflictResolutionReceiver.answerAbout(stored, contactMeta.modifyTime) { phoneCopyOf(parentAccountName, provider, rawContactId) }
        if (answer == null) {
            val since = if (stored.startsWith(ConflictResolutionReceiver.DECISION_REMOTE)) "was edited on the phone again after its Use Proton's, which no sync had applied yet"
                else "changed on Proton again after its Keep mine, which has not reached Proton"
            SyncLog.i(TAG, "Contact ${contactMeta.id} $since: asking again")
            ConflictResolutionReceiver.clearDecision(context, parentAccountName, contactMeta.id)
        }
        return answer
    }

    /** What raw contact [rawContactId] of the account's address book holds now (PhoneCopy.digestOf); null when it cannot be read. */
    private fun phoneCopyOf(parentAccountName: String, provider: ContentProviderClient, rawContactId: Long): String? =
        PhoneCopy.digestOf(PhoneCopyStore(provider, Account(parentAccountName, ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)).rows(rawContactId))

    /** One fetched contact's cards: merged and parsed ([vCard]), and as the decryptor read them ([read]). */
    internal class FetchedCard(val vCard: VCard, val read: ContactDecryptor.ReadCards)

    /**
     * Decrypt and parse the cards of one fetched contact.
     *
     * @return null where the loop used to skip the contact: nothing decrypted, or no vCard in the result.
     */
    internal fun decodeFetchedCard(
        parentAccountName: String,
        contactDetail: me.proton.sync.api.models.ContactDetail
    ): FetchedCard? {
        // Decrypt contact cards
        val read = contactDecryptor.readCards(
            parentAccountName,
            contactDetail.id,
            contactDetail.cards
        )

        // Parse vCard
        return parsedCard(read.vCard)?.let { FetchedCard(it, read) }
    }

    /**
     * What the record of contact [contactMeta] should have said: it was ahead of Proton's time, as an upload up to 2.2.9 left
     * it on a phone whose clock ran ahead (ContactRecordTimes.aheadOfProton, 2.2.10), and so said nothing of which version of
     * Proton's the phone holds. Now that Proton's copy is here ([card]):
     *  - the phone holds all of it ([phoneHoldsAll]): nothing changed on Proton since that upload, or nothing the phone is
     *    without. The record takes Proton's time, and the contact's rows stay as they are, but for what a version before
     *    2.2.10 left short in them, made whole in place (LegacyPhoneCopies.repair). Until round 10's review (round 8's last
     *    finding) such a contact was downloaded, which deleted what only the phone has: what those versions never sent, a post
     *    office box typed on the phone, the first of two organisations, a second nickname, the labels as typed;
     *  - it lacks something: a change made on Proton within the clock's lead, which 2.2.9 never saw. The record goes back
     *    before it (ContactRecordTimes.behind), so that this run and every later one treat the contact as any other changed
     *    on Proton: written, held where it is too large for the phone (R10-REV-9), or asked about once it is edited there
     *    ([activeConflictIds]);
     *  - it lacks something, and one of the user's rules keeps the phone's copy from Proton ([keptByRule]): an edit the rule
     *    held back, which changed or took away a value Proton has, and left the contact clean. The record takes Proton's
     *    time, and the rows stay as they are, as 2.2.9 left them (2.2.10, R13-CON-3: they were written over); a change made
     *    on Proton within the clock's lead stays unseen, as it was then;
     *  - it lacks something, and the rules cannot be judged this run: nothing is settled, and the next sync looks again. An edit
     *    of it made meanwhile waits for that ([activeConflictIds]).
     * A contact whose rows cannot be read keeps its record for the next sync.
     *
     * @return the record as it is now, which the rest of the download goes by; null when nothing was settled.
     */
    private suspend fun lookAgain(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        contactMeta: ContactMeta,
        card: FetchedCard,
        existing: ContactSyncEntity,
        nameMode: ContactNameMode,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
        activeConflictIds: MutableSet<String>
    ): ContactSyncEntity? {
        val rawContactId = existing.androidRawContactId ?: return existing
        val trimmed = card.read.trimmedVCard()?.let(::parsedCard)
        val look = phoneHoldsAll(provider, account, rawContactId, existing, card.vCard, trimmed, nameMode, filterSession)
        if (look == ContactsRunNotes.Look.UNJUDGED) {
            activeConflictIds += contactMeta.id
            runNotes?.lookedAgain(look)
            return null
        }
        // Read fresh: this sync may have recorded its groups since the pass began.
        val row = contactSyncDao.getByProtonId(parentAccountName, contactMeta.id) ?: existing
        val settled = if (look == ContactsRunNotes.Look.HOLDS_ALL) {
            val whole = LegacyPhoneCopies.repairWithNames(PhoneCopyStore(provider, account), row, card.vCard, trimmed) { contactSyncDao.upsert(it) }
                ?.let { LegacyPhoneCopies.recorded(row, card.vCard, trimmed) } ?: row
            whole.copy(lastModified = contactMeta.modifyTime).withNamesOf(card.vCard)
        } else if (look == ContactsRunNotes.Look.KEPT) {
            row.copy(lastModified = contactMeta.modifyTime).withNamesOf(card.vCard)
        } else {
            activeConflictIds += contactMeta.id
            row.copy(lastModified = ContactRecordTimes.behind(contactMeta.modifyTime))
        }
        contactSyncDao.upsert(settled)
        runNotes?.lookedAgain(look)
        SyncLog.d(TAG, "Contact ${contactMeta.id} was recorded ahead of Proton's time: ${look.found}")
        return settled
    }

    /**
     * Whether raw contact [rawContactId], with the sync record [existing], holds all that Proton's copy [server] does
     * (ProtonFieldForms.holdsAll; [trimmed] and the recorded display name as for an edit's upload,
     * [preserveServerOnlyProperties]), and where not, whether one of the account's rules keeps its copy from Proton
     * ([keptByRule], [filterSession]). Throws when the phone's rows cannot be read. Non-suspend, off [lookAgain].
     */
    private fun phoneHoldsAll(
        provider: ContentProviderClient, account: Account, rawContactId: Long, existing: ContactSyncEntity, server: VCard, trimmed: VCard?, nameMode: ContactNameMode,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
    ): ContactsRunNotes.Look {
        val phone = PhoneCopyStore(provider, account).read(rawContactId)
        phone.names = namesOf(nameMode, existing)
        val upload = buildVCardFromAndroid(provider, rawContactId, account, phone)
        if (phone.rows == null || upload == null) throw android.os.RemoteException("the rows of raw contact $rawContactId could not be read")
        // As its upload judges it, before what follows puts Proton's fields on it.
        val sent = VCard(upload)
        val holdsAll = ProtonFieldForms.holdsAll(upload, server, trimmed, phone, existing.serverFn, phone.names.nicknameLayout, ContactsMapper::isShowable, PhotoLikeness::samePicture)
        return ContactsRunNotes.Look.of(holdsAll) { keptByRule(sent, existing, filterSession) }
    }

    /**
     * Whether one of the account's rules keeps [card], the copy of [mapping]'s contact an upload would build, from Proton
     * (R13-CON-3), judged as [uploadModifiedContact] judges it, after the two steps on its name. Null where the rules cannot be
     * judged this run (the session is off, for want of Proton's groups) and one of them can hold an edit back. Non-suspend,
     * off [lookAgain].
     */
    private fun keptByRule(card: VCard, mapping: ContactSyncEntity, filterSession: me.proton.sync.contacts.filter.ContactFilterSession?): Boolean? {
        if (filterSession == null) {
            return if (StartOverContacts.holdsEdits(me.proton.sync.contacts.filter.ContactFilterStore.load(context, mapping.accountName))) null else false
        }
        stripInventedName(card, mapping)
        preserveServerDisplayName(card, mapping)
        return filterSession.keepsFromProton(card)
    }

    /**
     * Contact [contactMeta] left as it is on the phone for good, as nothing readable came of its cards: no vCard, or none any
     * key of the account opens. One recorded ahead of Proton takes Proton's time all the same (2.2.10, R10-REV-9), or every
     * sync would fetch it "again, once". That hides nothing: an edit of it on the phone is built on Proton's copy, which its
     * upload cannot read either, so it waits and is reported (ContactEditRefusals).
     */
    private suspend fun leaveUnread(parentAccountName: String, contactMeta: ContactMeta): ContactStep {
        if (runNotes?.recordedAhead(contactMeta.id) == true) try {
            contactSyncDao.getByProtonId(parentAccountName, contactMeta.id)?.let { contactSyncDao.upsert(it.copy(lastModified = contactMeta.modifyTime)) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not record Proton's time of ${contactMeta.id} (${e.javaClass.simpleName})")
        }
        return ContactStep.LEFT
    }

    /**
     * The branches that record what a card said without writing it to the phone: a backfill-only contact, a
     * contact a filter rule excludes, and one fetched only to be judged again while it carries an unsent
     * local edit.
     *
     * @return how the contact ends when it is finished here and the caller moves on to the next one, else null.
     */
    private suspend fun recordWithoutWriting(
        parentAccountName: String,
        contactMeta: ContactMeta,
        vCard: VCard,
        existing: me.proton.sync.db.entities.ContactSyncEntity?,
        existingMappings: Map<String, me.proton.sync.db.entities.ContactSyncEntity>,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
        backfillOnly: Set<String>,
        rejudgeNoWrite: Set<String>
    ): ContactStep? {
        if (contactMeta.id in backfillOnly) {
            existingMappings[contactMeta.id]?.let { row ->
                contactSyncDao.upsert(row.withNamesOf(vCard))
            }
            return ContactStep.LEFT
        }

        // Card phase: filter verdict with the decrypted card, the only place field-shape rules
        // such as "a display name and an email, with no first or last name" can be judged.
        // After the group resolution above so group names are available to the evaluation.
        val cardAction = filterSession?.cardVerdict(
            vCard = vCard,
            protonId = contactMeta.id,
            displayName = contactMeta.name,
            uid = contactMeta.uid,
            sizeBytes = contactMeta.size.toLong(),
            createTime = contactMeta.createTime,
            modifyTime = contactMeta.modifyTime,
            labelIds = contactMeta.labelIds ?: emptyList(),
        )

        // Same restriction as the header phase: a contact already on the phone is left
        // alone, so this can only ever decline to CREATE something. Removing an existing
        // contact is a separate, confirmed step.
        // Same reason as the header phase: a kept contact is still an excluded contact,
        // and the sweep needs to know that even though it is never asked about again.
        // With or without a phone row (B-107).
        val kept = filterSession?.isKept(contactMeta.id) == true
        if (filterSession != null && filterSession.applies &&
            cardAction == me.proton.sync.contacts.filter.RuleAction.EXCLUDE && kept
        ) {
            filterSession.recordStillExcluded(contactMeta.id)
        }
        if (filterSession != null && filterSession.applies &&
            cardAction == me.proton.sync.contacts.filter.RuleAction.EXCLUDE &&
            existing?.androidRawContactId != null && !kept
        ) {
            // Excluded, and already on the phone. Collected for confirmation; the existing
            // contact is left exactly as it is and is not overwritten by this download.
            filterSession.recordPendingRemoval(contactMeta.id, contactMeta.name)
            // Held for a prompt, not downloaded, so Proton's time and its groups would mark a change
            // as applied that never reached the phone. Same reasoning as the header-phase hold above
            // (judgeHeaderFilter); read fresh, as this sync may have recorded its groups since.
            val row = contactSyncDao.getByProtonId(parentAccountName, contactMeta.id) ?: existing
            contactSyncDao.upsert(
                row.copy(
                    syncTag = filterSession.tagFor(
                        me.proton.sync.contacts.filter.RuleAction.EXCLUDE,
                        contactMeta.labelIds ?: emptyList(),
                        contactMeta.name,
                        contactMeta.size.toLong(),
                    ),
                ).withNamesOf(vCard)
            )
            return ContactStep.HELD_FOR_ANSWER
        }

        // Never for a kept contact (B-107): "Keep on phone" outlives the row that a Remote-to-Local resync, contacts
        // switched off and on, or a backup import takes away, so a kept contact with no row is written below.
        if (filterSession != null && filterSession.applies &&
            cardAction == me.proton.sync.contacts.filter.RuleAction.EXCLUDE &&
            existing?.androidRawContactId == null && !kept
        ) {
            contactSyncDao.upsert(
                me.proton.sync.db.entities.ContactSyncEntity(
                    accountName = parentAccountName,
                    protonContactId = contactMeta.id,
                    androidRawContactId = null,
                    lastModified = contactMeta.modifyTime,
                    syncTag = filterSession.tagFor(
                        me.proton.sync.contacts.filter.RuleAction.EXCLUDE,
                        contactMeta.labelIds ?: emptyList(),
                        contactMeta.name,
                        contactMeta.size.toLong(),
                    ),
                    serverFn = vCard.formattedName?.value,
                    serverHasN = if (hasStructuredName(vCard)) 1 else 0,
                    serverGiven = recordedNamePart(vCard, vCard.structuredName?.given),
                    serverFamily = recordedNamePart(vCard, vCard.structuredName?.family),
                )
            )
            filterSession.countAppliedExclusion()
            return ContactStep.LEFT
        }

        if (contactMeta.id in rejudgeNoWrite) {
            // The filter verdict above has had its say, which is the whole reason this
            // contact was fetched. What remains is the write, and that is exactly what a
            // dirty row must not receive. The tag and the name columns are still recorded
            // so the contact counts as judged and is not fetched again next run.
            existingMappings[contactMeta.id]?.let { row ->
                contactSyncDao.upsert(
                    row.copy(
                        syncTag = filterSession?.tagFor(
                            cardAction ?: me.proton.sync.contacts.filter.RuleAction.SYNC,
                            contactMeta.labelIds ?: emptyList(),
                            contactMeta.name,
                            contactMeta.size.toLong(),
                        ) ?: row.syncTag,
                    ).withNamesOf(vCard)
                )
            }
            SyncLog.d(TAG, "Re-judged ${contactMeta.id} without writing; it has an unsent local edit")
            // It keeps the old name layout until its edit is uploaded; the name mode reaches it after that.
            return ContactStep.HELD
        }
        return null
    }

    /**
     * Contact [contactMeta], whose copy on Proton did not change since the phone took it, only its groups or the rules' verdict
     * (ContactsRunNotes.copyUnchanged): its [memberships] written, and nothing else of its rows (2.2.11, B-125). Written anew as
     * a whole, it lost what versions up to 2.2.9 never sent of it: a post office box, a second job, a relation's own label.
     * Since 2.2.13 so is one the name mode or the name repair owes its name (ContactsRunNotes.owesName): that first ([writeNameOnly]).
     */
    private suspend fun writeGroupsOnly(
        account: Account, provider: ContentProviderClient, contactMeta: ContactMeta, vCard: VCard, existing: ContactSyncEntity,
        memberships: ContactGroupLinks.Memberships, labels: ContactLabels, nameMode: ContactNameMode,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?
    ): ContactStep? {
        val rawContactId = existing.androidRawContactId ?: return null
        when (downloadTargetFor(provider, account, rawContactId)) {
            rawContactId -> Unit
            // Its row is gone from the phone: written anew, as any contact the phone has not.
            NEW_ROW -> return null
            else -> return leaveToItsEdit(provider, account, existing, memberships)
        }
        val named = if (runNotes?.owesName(contactMeta, existing) != true) existing
            else writeNameOnly(account, provider, rawContactId, vCard, existing, nameMode) ?: return leaveToItsEdit(provider, account, existing, memberships)
        val (wanted, recorded) = ContactGroupLinks.membershipWrite(memberships, contactMeta.labelIds, newRow = false, recorded = existing.serverLabels)
        val phone = PhoneCopyStore(provider, account)
        var settle: (() -> PhoneCopyStore.Downloaded)? = null
        if (wanted != null) {
            val memberOf = ContactGroupRows.groupsOf(provider, account, rawContactId) ?: return ContactStep.RETRY
            val gone = memberOf.filter { it !in wanted && it in labels.groupRowIds.values }
            val new = wanted.filter { it !in memberOf }
            if (gone.isNotEmpty() || new.isNotEmpty()) {
                // Only while no edit waits, in one step; an edit saved since is told by the rows from before it.
                val before = phone.rows(rawContactId)
                if (!ContactGroupRows.changeMemberships(provider, account, rawContactId, new, gone, onlyClean = true)) {
                    // Refused for an edit made since the look above: as if that had found it.
                    return if (downloadTargetFor(provider, account, rawContactId) == rawContactId) ContactStep.RETRY else leaveToItsEdit(provider, account, existing, memberships)
                }
                settle = { phone.settleGroups(rawContactId, before, new, gone) }
            }
        }
        val tag = filterSession?.takeIf { it.applies }?.tagFor(
            me.proton.sync.contacts.filter.RuleAction.SYNC, contactMeta.labelIds ?: emptyList(), contactMeta.name, contactMeta.size.toLong()
        )
        contactSyncDao.upsert(named.copy(syncTag = tag, serverLabels = recorded).withNamesOf(vCard))
        settle?.let { noteDownload(rawContactId, it()) }
        return ContactStep.WRITTEN
    }

    /**
     * The name of raw contact [rawContactId] alone written as the name mode [nameMode] has it (PhoneCopyStore.writeName, 2.2.13), and
     * recorded: the record as it is then, [existing] where there was nothing to write. Null for a contact edited on the phone since
     * its row was looked at, which keeps that edit; its name stays owed.
     */
    private suspend fun writeNameOnly(
        account: Account, provider: ContentProviderClient, rawContactId: Long, vCard: VCard, existing: ContactSyncEntity, nameMode: ContactNameMode
    ): ContactSyncEntity? {
        val settle = try {
            PhoneCopyStore(provider, account).writeName(rawContactId, vCard, nameMode, existing) ?: return existing
        } catch (e: android.content.OperationApplicationException) {
            if (downloadTargetFor(provider, account, rawContactId) == rawContactId) throw e
            return null
        }
        // The phone shows the first of Proton's display names now, as after a download.
        val named = existing.copy(serverFn = vCard.formattedName?.value).withNamesOf(vCard)
        contactSyncDao.upsert(named)
        noteDownload(rawContactId, settle())
        return named
    }

    /**
     * Before the upload (2.2.11, B-125).
     *  - A contact edited while this run fetched its group change ([leaveToItsEdit]), or whose groups could not be merged when it
     *    began, gets it now ([takeWebsGroups]); where that fails its edit waits. Returned are those, by their Proton ids: their
     *    upload would undo what was done in Proton web.
     *  - Once per account, the new contacts given up as the phone itself could not prepare them (their reason holds no answer of Proton's) are marked as edited: 2.2.9 could
     *    not write a label with a quotation mark (VCardText), and they stayed on this phone alone.
     * Never fails the sync.
     */
    private suspend fun prepareForUpload(
        account: Account, parentAccountName: String, provider: ContentProviderClient, headers: List<ContactMeta>, labels: ContactLabels,
        /** The labels Proton lists right before the upload, null when that is not known. */
        listedNow: Set<String>?
    ): Set<String> {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val waiting = HashSet<String>()
        try {
            val retriedKey = SyncPreferences.contactLocalRefusalsRetriedKey(parentAccountName)
            if (!prefs.getBoolean(retriedKey, false)) {
                val refused = ContactUploadRefusals.refusedIds(prefs, parentAccountName)
                val local = ContactUploadRefusals.tracked(prefs, parentAccountName).filter { (id, reason) -> id in refused && "HTTP " !in reason && "Proton code" !in reason }
                val marked = markKeptLocalDirty(account, provider, local.mapTo(HashSet()) { it.first }, "New contacts an older version could not write")
                marked.forEach { ContactUploadRefusals.forget(prefs, parentAccountName, it) }
                prefs.edit().putBoolean(retriedKey, true).apply()
            }
            val edited = dirtyRows(account, provider).orEmpty().toSet()
            if (edited.isEmpty()) return waiting
            val mappings = contactSyncDao.getAllByAccount(parentAccountName).filter { it.androidRawContactId in edited }.associateBy { it.protonContactId }
            contactsWithGroupDrift(account, parentAccountName, provider, headers.filter { it.id in mappings }, mappings, edited, labels, waiting, listedNow)
            if (waiting.isNotEmpty()) SyncLog.w(TAG, "The edits of ${waiting.size} contact(s) wait: their groups changed on Proton, and could not be written on this phone")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "The contacts to send could not all be prepared (${e.javaClass.simpleName})")
        }
        return waiting
    }

    /**
     * Why a contact in a group Proton could not be asked to make waits ([createMissingLabels]); [httpCode]: its answer, passed on for a 401 alone,
     * whose text is the session's own. A server error passed on would count as one about the contact itself (holdEditOfUnreadableCopy).
     */
    private fun groupNotMade(httpCode: Int) = ServerCardUnavailable(
        "Could not create a contact group on Proton: HTTP $httpCode", transient = true, httpCode = httpCode.takeIf { it == 401 }
    )

    /**
     * Write one decrypted contact to the phone, holding it instead when it is too large for the provider.
     *
     * [newlyHeld] and [activeConflictIds] are the caller's own collections, because the phases after the
     * download read what this adds to them.
     *
     * Its groups are [memberships] as far as this sync has a phone group for each (ContactGroupLinks.membershipWrite,
     * 2.2.10): a contact one of whose Proton groups has none this sync (the labels could not be read, or a group could
     * not be made) keeps the groups it has on the phone, where through 2.2.9 it lost them all, and its row records what
     * it was written with, so a later sync writes the rest (B-110).
     *
     * @return [ContactStep.WRITTEN], or why nothing was written.
     */
    private suspend fun writeFetchedContact(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        contactMeta: ContactMeta,
        vCard: VCard,
        existing: me.proton.sync.db.entities.ContactSyncEntity?,
        memberships: ContactGroupLinks.Memberships,
        nameMode: ContactNameMode,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
        downloadHolds: Map<String, ContactDownloadHolds.Hold>,
        newlyHeld: MutableList<String>,
        activeConflictIds: MutableSet<String>,
        /** The groups made on this phone that Proton does not have: the contact stays in them (2.2.11, B-125). */
        phoneOnlyGroups: Set<Long>
    ): ContactStep {
        val target = downloadTargetFor(provider, account, existing?.androidRawContactId)
            ?: return leaveToItsEdit(provider, account, existing, memberships) // downloadTargetFor logged why
        val groupsWritten = ContactGroupLinks.membershipWrite(
            memberships, contactMeta.labelIds, newRow = target == NEW_ROW, recorded = existing?.serverLabels
        )
        if (!memberships.known) {
            SyncLog.d(TAG, "Contact ${contactMeta.id}: not every Proton group of it has a phone group this sync; its groups on the phone are left as they are")
        }

        val phoneCopies = PhoneCopyStore(provider, account)
        val oldPortrait = if (target == NEW_ROW || ContactsMapper.portraitPhoto(vCard) != null) null else phoneCopies.protonsPortrait(target)
        val outcome = ContactsMapper.writeContact(
            provider = provider,
            vCard = vCard,
            account = account,
            existingRawContactId = target.takeIf { it != NEW_ROW },
            androidGroupIds = ContactGroupLinks.withPhoneOnly(groupsWritten.first, phoneOnlyGroups) {
                if (target == NEW_ROW) emptySet() else ContactGroupRows.groupsOf(provider, account, target)
            },
            nameMode = nameMode
        )
        if (outcome is ContactsMapper.WriteOutcome.RowChanged) {
            // Edited or deleted on the phone between that look at its row and the write (R10-REV-3): as if the look had found
            // it. The second look logs which it was; a row that is as it was then was refused for another reason.
            if (downloadTargetFor(provider, account, target) == target) throw outcome.cause
            return leaveToItsEdit(provider, account, existing, memberships)
        }
        if (outcome is ContactsMapper.WriteOutcome.TooLarge) {
            // Nothing written. When held, the phone's copy, if any, still counts as older than
            // Proton's, and its upload waits for the conflict check (see the header loop).
            if (handleTooLargeContact(parentAccountName, contactMeta, existing, target != NEW_ROW, outcome, filterSession, vCard)) {
                newlyHeld += contactMeta.id
                activeConflictIds += contactMeta.id
            }
            syncResult.stats.numSkippedEntries++
            return ContactStep.HELD
        }
        val rawContactId = (outcome as ContactsMapper.WriteOutcome.Written).rawContactId
        // What an edit made from here on is told by, once the photo is stored (settleDownload).
        val writtenCopy = phoneCopies.written(rawContactId)
        if (contactMeta.id in downloadHolds) {
            ContactDownloadHolds.release(
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(context),
                parentAccountName, contactMeta.id
            )
        }


        if (oldPortrait != null) phoneCopies.removePortrait(rawContactId, oldPortrait)

        // Update sync mapping, before the photos are stored (2.2.11, B-125): storing one marks the contact as edited, and an app
        // ended in between left a new contact to the next sync as one made on the phone, which put it on Proton twice, and one the
        // phone had as changed on both sides, so the user was asked about a change nobody made.
        // The filter verdict rides along in sync_tag so the next sync
        // can tell "already judged, nothing changed" from "needs judging again", and so a
        // rules change invalidates every cached verdict exactly once.
        contactSyncDao.upsert(
            ContactSyncEntity(
                accountName = parentAccountName,
                protonContactId = contactMeta.id,
                androidRawContactId = rawContactId,
                lastModified = contactMeta.modifyTime,
                syncTag = filterSession?.takeIf { it.applies }?.tagFor(
                    me.proton.sync.contacts.filter.RuleAction.SYNC,
                    contactMeta.labelIds ?: emptyList(),
                    contactMeta.name,
                    contactMeta.size.toLong(),
                ),
                // What the card actually said, recorded before Android gets to complete it.
                // The upload consults these so it never sends back a name the provider
                // invented; see ContactNameMode.
                serverFn = vCard.formattedName?.value,
                serverHasN = if (hasStructuredName(vCard)) 1 else 0,
                serverGiven = recordedNamePart(vCard, vCard.structuredName?.given),
                serverFamily = recordedNamePart(vCard, vCard.structuredName?.family),
                // Proton's groups as the phone now holds them (B-110): the upsert replaces the whole row.
                serverLabels = groupsWritten.second
            )
        )

        // Write the full-resolution photo to the display-photo asset URI.
        // The batch above only wrote the small Photo.PHOTO thumbnail (which Android
        // hard-caps at ~96x96); without this call, a high-res photo would round-trip
        // as a postage stamp on the device. Cheap no-op when the vCard has no photo.
        //
        // And restore Samsung's profile_card portrait row if the vCard carries a
        // second PHOTO marked with X-SAMSUNG-PORTRAIT=1. No-op when the vCard
        // has no portrait: but for one of Proton's that is gone there (oldPortrait above),
        // it leaves any pre-existing local row untouched, which
        // also handles the migration case where a user upgraded after setting
        // a portrait offline (we won't accidentally erase a row that hasn't yet
        // been mirrored to the cloud).
        val photoStored = ContactsMapper.writePhotos(provider, rawContactId, vCard, account, nameMode)
        settleDownload(provider, account, rawContactId, writtenCopy, photoStored)
        return ContactStep.WRITTEN
    }

    /**
     * The end of a contact's download (PhoneCopyStore.settleDownload, 2.2.10; non-suspend, off writeFetchedContact): its edit
     * flag cleared, so that nothing goes up that just came down, unless the user edited or deleted it on the phone since its
     * rows were written ([writtenCopy]: what they held then). What the rows hold now is noted for the run, without the photos
     * where the provider had not stored one yet ([photoStored] false): under a Remote to Local full re-sync it tells an edit
     * from a mark the provider sets later ([settleResyncContacts]).
     */
    private fun settleDownload(provider: ContentProviderClient, account: Account, rawContactId: Long, writtenCopy: String?, photoStored: Boolean) {
        noteDownload(rawContactId, PhoneCopyStore(provider, account).settleDownload(rawContactId, writtenCopy, photoStored))
    }

    /** Notes for the run how a download [left] raw contact [rawContactId] ([settleDownload]). */
    private fun noteDownload(rawContactId: Long, left: PhoneCopyStore.Downloaded) {
        if (left.edited) {
            runNotes?.foundEdited(rawContactId)
            SyncLog.i(TAG, "Raw contact $rawContactId was changed on the phone while its download was finished; that change goes up as an edit")
        }
        runNotes?.downloaded(rawContactId, left)
    }

    /**
     * How a contact ends that [downloadTargetFor], or the batch's own look, kept from being written (2.2.10): for an edit
     * made on the phone meanwhile, [ContactStep.EDITED]. Where Proton's copy changed as well, both versions stay as they are,
     * and the upload leaves the contact to the next sync, which finds it changed on both sides and asks which version to keep
     * ([passesConflictGate]). Fetched only to be looked at again (a rule, the name mode, its groups), its edit goes up in this
     * run, as that of a contact edited before the run does: with Proton's groups ([memberships]) added on the phone where this
     * download was to bring them after a group an older version left had gone (ContactGroupLinks.STALE_GROUPS), or its upload
     * would take the contact out of them ([carryEdits]). Not where it was to take off a name the repair took off on Proton
     * (ContactNameRepair.STALE_NAME, R10-REV-4): its groups are as they were, and adding Proton's undid an edit that took it
     * out of one. Non-suspend.
     */
    private fun leaveToItsEdit(
        provider: ContentProviderClient,
        account: Account,
        existing: ContactSyncEntity?,
        memberships: ContactGroupLinks.Memberships
    ): ContactStep {
        val rawContactId = existing?.androidRawContactId ?: return ContactStep.HELD
        if (runNotes?.editedMeanwhile(rawContactId) != true) return ContactStep.HELD
        val memberOf = if (existing.serverLabels != ContactGroupLinks.STALE_GROUPS) null
            else ContactGroupRows.groupsOf(provider, account, rawContactId)
        if (memberOf != null) ContactGroupRows.addMemberships(provider, account, rawContactId, memberships.groupRowIds - memberOf)
        return ContactStep.EDITED
    }

    private suspend fun uploadDirtyContacts(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        activeConflictIds: Set<String> = emptySet(),
        uploadGroups: UploadGroups = UploadGroups(mutableMapOf(), emptySet()),
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession? = null,
        /** Read here rather than passed from the caller so a manual upload-only run agrees with it. */
        nameMode: ContactNameMode = ContactNameMode.of(context, parentAccountName)
    ) {
        // Under a Remote-to-Local full re-sync's record, the downloaded contacts the phone marked are settled before this
        // (performContactsSync, settleResyncContacts, B-092): what is dirty here are the phone's own changes.
        val dirtyContacts = snapshotDirtyContacts(account, provider) ?: return
        val orphanedDeletedIds = mutableListOf<Long>()

        val pendingCreates = mutableListOf<Pair<Long, List<ContactCard>>>()
        // New contacts Proton refused this run (raw id, reason for the user), for one notification.
        val refusedCreates = mutableListOf<Pair<Long, String>>()
        val tally = UploadTally()
        if (dirtyContacts.isNotEmpty()) {
            SyncLog.i(TAG, "Uploading ${dirtyContacts.size} dirty contacts to Proton")
        }
        for (dc in dirtyContacts) {
                val rawContactId = dc.rawContactId
                val deleted = dc.deleted

                // Find the Proton contact ID from our mapping
                val mapping = contactSyncDao.getByAndroidId(parentAccountName, rawContactId)

                if (deleted == 1 && mapping == null) {
                    // Orphaned deleted contact — batch cleanup below
                    orphanedDeletedIds.add(rawContactId)
                    continue
                }

                if (!passesConflictGate(dc, mapping, activeConflictIds)) continue

                try {
                    if (deleted == 1 && mapping != null) {
                        uploadLocalDeletion(account, parentAccountName, provider, syncResult, rawContactId, mapping)
                    } else {
                        uploadModifiedContact(
                            account, parentAccountName, provider, syncResult, rawContactId, mapping, nameMode,
                            filterSession, uploadGroups, pendingCreates, refusedCreates, tally,
                            dirtyContacts.size
                        )
                    }
                } catch (e: ServerCardUnavailable) {
                    // Proton's copy could not be read, so the edit waits rather than going up without the
                    // KEY, X-PM-* and UID only that copy has. Counted like a refused update (2.2.10).
                    holdEditOfUnreadableCopy(e, parentAccountName, syncResult, rawContactId, tally)
                } catch (e: ContactDecryptor.EncryptionUnavailable) {
                    // Never cleared: the keys were unusable this run; the edit is still good and belongs on
                    // Proton, so it waits for a sync that can encrypt it rather than being dropped. Since
                    // 2.2.10 the user hears of it (holdUnencryptable).
                    holdUnencryptable(e, parentAccountName, syncResult, rawContactId, mapping != null, tally)
                } catch (e: IllegalArgumentException) {
                    // A card that cannot be SERIALISED is not a card that should be thrown away.
                    // This lands here when even a repaired vCard is refused, and clearing the dirty
                    // flag would discard an edit the user made and never retry it. Held instead,
                    // exactly like the unusable-keys case above.
                    SyncLog.w(TAG, "Holding contact $rawContactId: its vCard cannot be written (${e.message})")
                    if (mapping == null && deleted == 0) {
                        // A new contact held this way was retried every sync and never mentioned. Count it
                        // like a refusal, so the user hears about it and the retries stop after three.
                        recordCreateRefusal(
                            provider, account, parentAccountName, rawContactId, "vCard cannot be written",
                            context.getString(me.proton.sync.R.string.notification_contacts_rejected_local_reason),
                            refusedCreates
                        )
                    } else if (deleted == 0) {
                        // An edit held this way was too (until 2.2.10): it stays pending, and counts like a refused
                        // update, so the user hears about it (ContactEditRefusals).
                        reportEditNotSent(parentAccountName, syncResult, rawContactId, null, localEditReason())
                    }
                    syncResult.stats.numSkippedEntries++
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // Latent today, because runUninterruptible's scope is never cancelled, but the generic catch
                    // below counts a failure of the contact (a new one's strikes give it up), so a cancellation
                    // arriving here would be taken for the contact's own. flushBatchCreate already rethrows for the
                    // same reason.
                    throw e
                } catch (e: Exception) {
                    // Settled off this suspend function since 2.2.10, for the ART limits (contactUploadThrew).
                    contactUploadThrew(e, account, parentAccountName, provider, syncResult, rawContactId, deleted, mapping != null, refusedCreates, tally)
                }
            }

        // Flush remaining batch creates
        if (pendingCreates.isNotEmpty()) {
            flushBatchCreate(pendingCreates.toList(), parentAccountName, provider, account, syncResult, refusedCreates)
            pendingCreates.clear()
        }
        notifyRefusedCreates(parentAccountName, provider, refusedCreates)
        settleUnexpectedEdits(parentAccountName, syncResult, tally.unexpectedEdits)
        settleServerErrors(parentAccountName, syncResult, tally)
        settleEditRefusals(parentAccountName, provider, dirtyContacts)
        if (tally.processedUpdates > 0 && tally.processedUpdates % 50 != 0) {
            SyncLog.i(TAG, "Uploaded ${tally.processedUpdates} contact updates total")
        }

        deleteUnmappedTombstones(account, provider, orphanedDeletedIds)
        pruneDeletionRefusals(parentAccountName, dirtyContacts)
        noticeRefusedDeletions(parentAccountName, provider)
    }

    /** One dirty raw contact, as read for upload. */
    private data class DirtyContact(val rawContactId: Long, val deleted: Int)

    /**
     * The dirty raw contacts of this account, read into a list before anything writes.
     *
     * @return null when the provider gives no cursor, which means the caller has nothing to do.
     */
    private fun snapshotDirtyContacts(
        account: Account,
        provider: ContentProviderClient
    ): List<DirtyContact>? {
        SyncLog.d(TAG, "Checking dirty contacts for account=${account.name} type=${account.type}")
        // A photo the provider stored only after its contact's download was done marks that contact, but is no edit.
        for ((rawContactId, left) in runNotes?.latePhotos().orEmpty()) PhoneCopyStore(provider, account).settleLatePhoto(rawContactId, left)
        val cursor = provider.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(
                ContactsContract.RawContacts._ID,
                ContactsContract.RawContacts.DELETED
            ),
            "${ContactsContract.RawContacts.DIRTY} = 1 AND " +
                "${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND " +
                "${ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND " +
                // A download that failed part way and could not be removed: never Proton's to receive.
                "(${ContactsContract.RawContacts.SYNC4} IS NULL OR ${ContactsContract.RawContacts.SYNC4} != ?)",
            arrayOf(account.name, account.type, ContactsMapper.PARTIAL_WRITE_MARKER),
            null
        ) ?: return null

        SyncLog.d(TAG, "Found ${cursor.count} dirty contacts")

        // Snapshot dirty contacts so cursor isn't invalidated by clearDirtyFlag updates
        val dirtyContacts = mutableListOf<DirtyContact>()
        try {
            while (cursor.moveToNext()) {
                dirtyContacts.add(DirtyContact(cursor.getLong(0), cursor.getInt(1)))
            }
        } finally {
            cursor.close()
        }
        runNotes?.uploading(dirtyContacts.map { it.rawContactId })
        return dirtyContacts
    }

    /** Tell the user about new contacts Proton would not take, or withdraw the notice when none are stuck. */
    private fun notifyRefusedCreates(
        parentAccountName: String,
        provider: ContentProviderClient,
        refusedCreates: List<Pair<Long, String>>
    ) {
        // Every refusal, not only the third: a contact that cannot reach Proton exists nowhere else, and
        // the user should know from the first failed attempt, with the name and the reason. The list is
        // everything still stuck, so a new refusal cannot replace the notice about an earlier one; it
        // is posted only when something failed in this run, and withdrawn once nothing is stuck. Also
        // posted again after an account rename took it down while it showed (ContactNoticeReposts).
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val stillStuck = ContactUploadRefusals.tracked(prefs, parentAccountName)
        val repost = ContactNoticeReposts.isMarked(prefs, parentAccountName, ContactNoticeReposts.Notice.REJECTED)
        val notice = ContactNoticeReposts.refusedCreates(refusedCreates.isNotEmpty(), stillStuck.isNotEmpty(), repost)
        if (notice == ContactDeletionFailures.Notice.POST) {
            SyncNotificationHelper.notifyContactsRejected(
                context, parentAccountName,
                stillStuck.map { (rawId, reason) -> displayNameOf(provider, rawId) to reason }
            )
        } else if (notice == ContactDeletionFailures.Notice.CANCEL) {
            SyncNotificationHelper.cancelContactsRejected(context, parentAccountName)
        }
        if (repost) ContactNoticeReposts.clear(prefs, parentAccountName, ContactNoticeReposts.Notice.REJECTED)
    }

    /** Remove the local tombstones of contacts Proton never knew, which nothing else would clean up. */
    private fun deleteUnmappedTombstones(
        account: Account,
        provider: ContentProviderClient,
        orphanedDeletedIds: List<Long>
    ) {
        // Batch-delete orphaned deleted contacts (no server mapping, already deleted locally)
        if (orphanedDeletedIds.isNotEmpty()) {
            SyncLog.i(TAG, "Cleaning up ${orphanedDeletedIds.size} orphaned deleted contacts")
            for (id in orphanedDeletedIds) {
                try {
                    provider.delete(
                        SyncUtils.asCallerSyncAdapter(
                            ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, id),
                            account
                        ),
                        null, null
                    )
                } catch (e: Exception) {
                    // Ignore individual cleanup failures
                }
            }
        }
    }

    /**
     * Batch-create up to 10 contacts in one API call (the batch size Proton's web client uses,
     * WebClients ADD_CONTACTS_MAX_SIZE).
     *
     * A contact that does not reach Proton keeps its dirty flag, because it exists only on this
     * phone and the orphan sweep deletes unmapped contacts that are not dirty. What happens instead
     * depends on why it failed (see [ContactUploadRefusals]): no connection, a timeout, a server
     * error, rate limiting or an expired session leave the whole batch pending with no strike; a
     * batch Proton refuses outright is retried one contact at a time, so one bad contact cannot hold
     * back the other nine; a contact Proton refuses counts a strike, and after three the app stops.
     * Never throws except for cancellation.
     */
    @Suppress("UNCHECKED_CAST")
    private suspend fun flushBatchCreate(
        creates: List<Pair<Long, List<ContactCard>>>,
        parentAccountName: String,
        provider: ContentProviderClient,
        account: Account,
        syncResult: SyncResult,
        refused: MutableList<Pair<Long, String>>,
        /** The Labels value to send; null: by the cards (see below). */
        labels: Int? = null
    ) {
        if (creates.isEmpty()) return
        if (labels == null) {
            // Deleted on the phone since it was queued (2.2.11, B-125): created all the same, and off Proton with the next sync only.
            val (gone, live) = creates.partition { (rawContactId, _) -> PhoneCopyStore(provider, account).isDeleted(rawContactId) }
            gone.forEach { (rawContactId, _) -> runNotes?.foundEdited(rawContactId) }
            if (gone.isNotEmpty()) {
                SyncLog.i(TAG, "${gone.size} new contact(s) were deleted on the phone before they went to Proton")
                return flushBatchCreate(live, parentAccountName, provider, account, syncResult, refused)
            }
            // Proton web creates a contact whose cards carry CATEGORIES with Labels=INCLUDE (1), so Proton puts it into
            // those groups, any other with IGNORE (0) (WebClients contacts/hooks/useSaveVCardContact.tsx), and a mixed
            // batch goes up as two (ContactMergingContent.tsx, splitEncryptedContacts). Created with IGNORE through
            // 2.2.7, a contact made in a group on the phone could reach Proton outside it (B-100).
            val (grouped, ungrouped) = creates.partition { (_, cards) -> CreateContactRequest.carriesCategories(cards) }
            flushBatchCreate(grouped, parentAccountName, provider, account, syncResult, refused, CreateContactRequest.LABELS_INCLUDE)
            flushBatchCreate(ungrouped, parentAccountName, provider, account, syncResult, refused, CreateContactRequest.LABELS_IGNORE)
            return
        }
        // A contact refused with its groups is sent once more without them before a refusal counts: Proton web offers
        // groups only with a paid plan, and a group the app could not create must not cost the contact its upload.
        val withGroups = labels == CreateContactRequest.LABELS_INCLUDE
        SyncLog.i(TAG, "Batch-creating ${creates.size} contacts on Proton" + if (withGroups) ", with their groups" else "")

        val bodies = creates.map { (_, cards) -> CreateContactBody(cards = cards) }
        val response = try {
            apiClient.createContacts(parentAccountName, CreateContactRequest(contacts = bodies, labels = labels))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not reach Proton to create ${creates.size} contact(s) (${e.javaClass.simpleName}); they stay pending for the next sync")
            syncResult.stats.numIoExceptions++
            // Counted with no reason, the run's failure read "Sync incomplete", an unexpected error, also when the
            // network was why. With the exception its cause is named (NetworkCause); no contact's content is in it.
            SyncUtils.recordSwallowedFailure("contacts", parentAccountName, "Could not send ${creates.size} new contact(s) to Proton", e)
            return
        }

        if (!response.isSuccessful) {
            val code = response.code()
            val errorBody = try { response.errorBody()?.string() } catch (_: Exception) { null }
            val protonCode = me.proton.sync.api.protonErrorCode(errorBody)
            val detail = "HTTP $code" + (protonCode?.let { ", Proton code $it" } ?: "")
            // A human verification (422 with Code 9001) is the session's too since 2.2.10: taken for a refusal, it sent each
            // contact alone, counted strikes and gave the new contacts up at the third sync, with no run failing, so the
            // verification was never asked for (ContactUploadRefusals.isTransient).
            if (ContactUploadRefusals.isTransient(code, protonCode)) {
                SyncLog.w(TAG, "Batch contact create failed ($detail); ${creates.size} contact(s) stay pending for the next sync")
                syncResult.stats.numIoExceptions++
                // Its HTTP status as the run's reason (B-019); not a 401 (see the update above).
                if (code != 401) {
                    SyncUtils.recordSwallowedFailure("contacts", parentAccountName, "Could not send ${creates.size} new contact(s) to Proton: HTTP $code")
                }
                return
            }
            if (creates.size > 1) {
                SyncLog.w(TAG, "Batch contact create refused ($detail); retrying the ${creates.size} contacts one at a time")
                for (single in creates) {
                    flushBatchCreate(listOf(single), parentAccountName, provider, account, syncResult, refused, labels)
                }
                return
            }
            if (withGroups) {
                SyncLog.w(TAG, "Proton refused new contact ${creates[0].first} with its groups ($detail); sending it without them")
                flushBatchCreate(creates, parentAccountName, provider, account, syncResult, refused, CreateContactRequest.LABELS_IGNORE)
                return
            }
            val protonError = protonErrorText(errorBody)
            recordCreateRefusal(
                provider, account, parentAccountName, creates[0].first, detail,
                protonError?.let { "$it ($detail)" } ?: detail, refused
            )
            syncResult.stats.numSkippedEntries++
            return
        }

        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val body = response.body()
        val responsesList = body?.get("Responses") as? List<Map<*, *>> ?: emptyList()
        val withoutGroups = mutableListOf<Pair<Long, List<ContactCard>>>()
        for ((index, pair) in creates.withIndex()) {
            val (rawContactId, _) = pair
            val resp = responsesList.getOrNull(index)
            val innerResp = resp?.get("Response") as? Map<*, *>
            val innerCode = (innerResp?.get("Code") as? Number)?.toInt()
            if (innerCode == 1000 || innerCode == 1001) {
                val contact = innerResp?.get("Contact") as? Map<*, *>
                val protonContactId = contact?.get("ID") as? String
                if (protonContactId != null) {
                    contactSyncDao.upsert(recordAfterCreate(parentAccountName, protonContactId, rawContactId, innerResp, withGroups))
                } else {
                    // Created, but the reply carries no id to map it by. The next sync links this row to
                    // Proton's copy by the uid stored in SYNC1 (adoptPendingCreates); keeping it dirty
                    // instead would create a second copy on Proton.
                    SyncLog.w(TAG, "Proton created contact $rawContactId but returned no id; the next sync links it to Proton's copy")
                }
                ContactUploadRefusals.forget(prefs, parentAccountName, rawContactId)
                createdOnProton(provider, account, rawContactId)
                syncResult.stats.numInserts++
            } else if (withGroups && innerCode != null) {
                // Refused with its groups: sent again without them below (only a real answer; a missing one could
                // mean Proton created it).
                withoutGroups += pair
            } else {
                // A refusal, or no verdict at all for this contact (a short or unreadable reply). The
                // second counts as a strike too: retried freely, a reply format this code no longer
                // understands would create a new copy on Proton at every sync.
                val reason = innerCode?.let { "Proton code $it" } ?: "no answer in Proton's reply"
                val protonError = (innerResp?.get("Error") as? String)?.takeIf { it.isNotBlank() }
                recordCreateRefusal(
                    provider, account, parentAccountName, rawContactId, reason,
                    protonError?.let { "$it ($reason)" } ?: reason, refused
                )
                syncResult.stats.numSkippedEntries++
            }
        }
        SyncLog.i(TAG, "Batch create completed: ${creates.size} contacts processed")
        if (withoutGroups.isNotEmpty()) {
            SyncLog.w(TAG, "Proton refused ${withoutGroups.size} new contact(s) with their groups; sending them without them")
            flushBatchCreate(withoutGroups, parentAccountName, provider, account, syncResult, refused, CreateContactRequest.LABELS_IGNORE)
        }
    }

    /**
     * Count a refusal of a contact created on the phone and, on the third, stop retrying it.
     * Giving up clears the dirty flag and records the contact in [ContactUploadRefusals], which is
     * what keeps the orphan sweep from deleting it. The contact stays on the phone.
     *
     * Not one the user edited while that third attempt ran (2.2.10, R10-REV-7): the notice of the
     * second had just named it, Proton refused the version from before the correction, and giving up
     * then left the corrected contact on this phone for good, unsent. It stays pending and gets its
     * attempts anew.
     *
     * @param reason codes only, for the log.
     * @param userReason Proton's own message where it sent one, for the notification only: it can
     *   quote what the contact holds, so it never goes to the log.
     * @param refused every refusal of this run, (raw id, [userReason]), for the notification.
     */
    private fun recordCreateRefusal(
        provider: ContentProviderClient,
        account: Account,
        parentAccountName: String,
        rawContactId: Long,
        reason: String,
        userReason: String,
        refused: MutableList<Pair<Long, String>>
    ) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val attempt = ContactUploadRefusals.recordStrike(prefs, parentAccountName, rawContactId, userReason)
        if (attempt >= ContactUploadRefusals.MAX_ATTEMPTS && PhoneCopyStore(provider, account).changedSince(rawContactId, runNotes?.sentCopy(rawContactId))) {
            ContactUploadRefusals.forget(prefs, parentAccountName, rawContactId)
            runNotes?.foundEdited(rawContactId)
            SyncLog.w(TAG, "Proton refused new contact $rawContactId ($reason), attempt $attempt, but it was changed on the phone meanwhile: it stays pending, and its attempts start again")
            return
        }
        if (attempt >= ContactUploadRefusals.MAX_ATTEMPTS) {
            // Protect first, synchronously, then clear the flag: the other order, or a protection still
            // waiting to be written, leaves a clean, unmapped, unprotected row, which the sweep deletes.
            if (ContactUploadRefusals.markRefused(prefs, parentAccountName, rawContactId)) {
                SyncUtils.clearContactDirtyFlag(provider, account, rawContactId, TAG, onlyIfNotDeleted = true)
                SyncLog.e(TAG, "Proton refused new contact $rawContactId ($reason), attempt $attempt of ${ContactUploadRefusals.MAX_ATTEMPTS}: giving up; it stays on this phone only")
            } else {
                SyncLog.w(TAG, "New contact $rawContactId refused ($reason) but its protection could not be saved; it stays pending")
            }
        } else {
            SyncLog.w(TAG, "Proton refused new contact $rawContactId ($reason), attempt $attempt of ${ContactUploadRefusals.MAX_ATTEMPTS}: it stays pending and is retried next sync")
        }
        refused += rawContactId to userReason
    }

    /**
     * The contacts created on the phone that the app gave up creating on Proton, after dropping any
     * that no longer exist. If the phone's contacts cannot be read, nothing is dropped.
     */
    private fun refusedCreateIds(account: Account, parentAccountName: String, provider: ContentProviderClient): Set<Long> {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val tracked = ContactUploadRefusals.refusedIds(prefs, parentAccountName)
        val live = try {
            provider.query(
                ContactsContract.RawContacts.CONTENT_URI,
                arrayOf(ContactsContract.RawContacts._ID),
                "${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND ${ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND " +
                    "${ContactsContract.RawContacts.DELETED} = 0",
                arrayOf(account.name, account.type),
                null
            )?.use { c -> HashSet<Long>().also { ids -> while (c.moveToNext()) ids.add(c.getLong(0)) } }
        } catch (e: Exception) {
            null
        }
        if (live != null) ContactUploadRefusals.retain(prefs, parentAccountName) { it in live }
        return if (live != null) tracked.filterTo(HashSet()) { it in live } else tracked
    }

    /** The "Error" message of a Proton JSON error body, for the user-facing notification only. */
    private fun protonErrorText(body: String?): String? = try {
        body?.let { org.json.JSONObject(it).optString("Error") }?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    /**
     * The uid a contact created on the phone uploads with, the same on every attempt: read from the raw
     * contact's SYNC1 column, or made and stored there on the first attempt. Null if it cannot be
     * stored, in which case the caller uses a one-off uid (no loss, only no protection against a
     * duplicate after a lost reply). This app writes nothing else to SYNC1.
     *
     * With it, before each attempt, go the marks of a phone copy that is what Proton gets (2.2.10): its rows
     * are no older download's (ContactsMapper.ROWS_VERSION), and the phone shows all of [vCard], built from
     * [phone] (ShownFields). Before, not once Proton took it: a create whose reply was lost is linked by the
     * next sync ([adoptPendingCreates]), whose upload then needs them (R8C-REV-7), and nothing is left to
     * write after the edit is cleared ([createdOnProton]).
     */
    private fun pendingCreateUid(
        provider: ContentProviderClient,
        account: Account,
        parentAccountName: String,
        rawContactId: Long,
        vCard: VCard,
        phone: PhoneCopy
    ): String? = try {
        val itemUri = ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, rawContactId)
        val stored = provider.query(itemUri, arrayOf(ContactsContract.RawContacts.SYNC1), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }?.takeIf { it.isNotBlank() }
            // Proton has that one already, under a contact another row is (2.2.11, B-127): kept beside its copy after a start-over,
            // it was refused at every sync under it.
            ?.takeUnless { uid ->
                runNotes?.listedWith(setOf(uid)).orEmpty().keys.any { id ->
                    val owner = runBlocking { contactSyncDao.getByProtonId(parentAccountName, id) }?.androidRawContactId
                    owner != null && owner != rawContactId
                }
            }
        val uid = stored ?: newContactUid()
        val shown = ShownFields.ofCreate(vCard, PhoneCopy.digestOf(phone.rows), phone.photoRows, phone.borrowed)
        val values = ContentValues().apply {
            put(ContactsContract.RawContacts.SYNC1, uid)
            put(ContactsContract.RawContacts.SYNC2, ContactsMapper.ROWS_VERSION)
            put(ContactsContract.RawContacts.SYNC3, shown.text())
        }
        val written = try {
            provider.update(SyncUtils.asCallerSyncAdapter(itemUri, account), values, null, null) > 0
        } catch (e: Exception) {
            if (stored == null) throw e else false
        }
        if (written) uid else stored
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not keep a stable uid for new contact $rawContactId: ${e.javaClass.simpleName}")
        null
    }

    /**
     * The records of contacts that are no longer in the phone's contacts storage lose their raw contact id (VanishedRows, 2.2.12),
     * before this sync reads them: the header pass then finds each missing on the phone, and brings it back. With it goes the note
     * of an update without an answer, which was about that row. What the app keeps by raw contact id of rows that are gone goes too,
     * as Android can give those ids to other contacts: the new contacts Proton refused, those a rule holds back, the edits and the
     * deletions it refused. Only after a look the storage answered; never a word to Proton.
     */
    private suspend fun unlinkVanishedRows(account: Account, parentAccountName: String, provider: ContentProviderClient) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val keptLocal = me.proton.sync.contacts.filter.ContactFilterStore.keptLocalIds(context, parentAccountName)
        val others = keptLocal + ContactUploadRefusals.tracked(prefs, parentAccountName).map { it.first } + ContactEditRefusals.strikesOf(prefs, parentAccountName).keys
        val storage = VanishedRows.PhoneStorage(context, account, parentAccountName) { uri, columns, where, args -> provider.query(uri, columns, where, args, null) }
        val known = VanishedRows.Known.of(context, prefs, parentAccountName)
        suspend fun look() = VanishedRows.find(storage, contactSyncDao.getAllByAccount(parentAccountName), others, known)
        // Asked once more where the storage was only busy: this sync goes on by its records.
        val found = look() ?: run { kotlinx.coroutines.delay(500); look() }
        if (found == null) {
            SyncLog.w(TAG, "The phone's contacts storage gave no sure answer whether every contact is still there; the next sync looks again")
            return
        }
        // A row left without a record stays until its contact came down again, which gets what only the phone has of it.
        if (found.left.isNotEmpty()) prefs.edit().putBoolean(SyncPreferences.startOverContactsKey(parentAccountName), true).commit()
        // All in one step: with one of two records of a row gone, the other would pass for its own.
        if (found.records.isNotEmpty()) {
            contactSyncDao.upsertAll(found.records.map { it.copy(androidRawContactId = null, sentCards = null) })
            SyncLog.w(TAG, "${found.records.size} contact(s) of $parentAccountName are no longer in this phone's contacts storage, though not deleted there; they come down again")
        }
        val there = { rawContactId: Long -> rawContactId !in found.gone }
        ContactUploadRefusals.retain(prefs, parentAccountName, there)
        ContactEditRefusals.retain(prefs, parentAccountName, there)
        ContactDeletionFailures.retain(prefs, parentAccountName, there)
        me.proton.sync.contacts.filter.ContactFilterStore.retainKeptLocal(context, parentAccountName, keptLocal - found.gone)
        // Last: a look that ended early is made again.
        if (found.state.created != null && found.state.created != known.createdBefore) {
            prefs.edit().putLong(SyncPreferences.contactStorageCreatedKey(parentAccountName), found.state.created).apply()
        }
    }

    /**
     * What an earlier sync sent and never heard back about, settled before this one reads its records: new contacts Proton
     * created ([adoptPendingCreates]), and updates it took ([takeLostAnswers], 2.2.10). First the records of contacts gone from
     * the phone ([unlinkVanishedRows]; here, so that performContactsSync does not grow: the ART limits).
     */
    private suspend fun settleLostAnswers(
        account: Account, parentAccountName: String, provider: ContentProviderClient, headers: List<ContactMeta>
    ) {
        unlinkVanishedRows(account, parentAccountName, provider)
        adoptPendingCreates(account, parentAccountName, provider, headers)
        takeLostAnswers(PhoneCopyStore(provider, account), parentAccountName, headers)
    }

    /**
     * The contacts with an update whose answer never came (SentCards, 2.2.10) that Proton lists as changed since: Proton's copy
     * of each is read, and where it is the one that update sent, its record takes Proton's time ([tookUpdate]). The header pass
     * then finds it unchanged there, and its edit goes up in this run, with whatever the user changed since, where it asked
     * which of the two versions to keep, both the same edit. One that did not reach Proton goes up like any edit, and one
     * changed there by somebody else is asked about. A connection that breaks here fails the run, as its next read would.
     */
    private suspend fun takeLostAnswers(phone: PhoneCopyStore, parentAccountName: String, headers: List<ContactMeta>) {
        val unanswered = contactSyncDao.withSentCards(parentAccountName).associateBy { it.protonContactId }
        if (unanswered.isEmpty()) return
        var taken = 0
        for (header in headers) {
            val mapping = unanswered[header.id]?.takeIf { it.lastModified < header.modifyTime } ?: continue
            if (tookUpdate(phone, mapping, labelKey(header.labelIds))) taken++
        }
        if (taken > 0) SyncLog.i(TAG, "Proton had taken $taken contact update(s) whose answer never came; they count as sent, not as changed there")
    }

    /**
     * Whether Proton's copy of [mapping]'s contact is the one this app sent last ([takeLostAnswers]); its record then says so,
     * and the phone's record of what it shows ([phone]) is the one that update was to leave. Another copy ends the note. One
     * that cannot be read leaves it to the next sync.
     */
    private suspend fun tookUpdate(phone: PhoneCopyStore, mapping: ContactSyncEntity, listed: String): Boolean {
        val id = mapping.protonContactId
        val note = SentCards.read(mapping.sentCards) ?: return false
        val response = apiClient.getContact(mapping.accountName, id)
        val detail = response.body()?.contact
        if (detail == null) {
            SyncLog.w(TAG, "Could not read contact $id, whose last update had no answer (HTTP ${response.code()})")
            return false
        }
        val took = SentCards.digestOf(detail.cards) == note.digest
        if (took && note.shown != null) mapping.androidRawContactId?.let { phone.showing(it, note.shown) }
        // The groups that update named are the ones agreed on with it, or the phone's own change would come back as one made in web
        // (2.2.11). Not known where Proton's copy has no address, as Proton then lists none (labelsAfterUpload). Also where the copy was
        // changed since and [listed], its groups now, are still the ones named.
        val groups = when {
            note.labels == null || mapping.serverLabels == ContactNameRepair.STALE_NAME || !took && listed != note.labels -> mapping.serverLabels
            detail.contactEmails.isNullOrEmpty() -> null
            else -> note.labels
        }
        contactSyncDao.upsert(mapping.copy(lastModified = if (took) detail.modifyTime else mapping.lastModified, sentCards = null, serverLabels = groups))
        SyncLog.d(TAG, "Contact $id: the last update sent had no answer, and Proton " + if (took) "had taken it" else "has another copy")
        return took
    }

    /**
     * Link contacts created on the phone to the copy Proton already has, when a create reached Proton
     * but its reply did not reach the phone (a timeout, a dropped connection, a gateway error). Such a
     * contact stays pending and unmapped, so without this the download inserted Proton's copy as a
     * second contact and the retry created a third on Proton. Matched by the stable uid the upload
     * stores in SYNC1; runs before the mappings are read. A copy untouched since its create is recorded
     * as current, so the upload sends the phone's version as an update; a copy changed on Proton since
     * then is recorded at its create time, so the download sees that change instead of hiding it.
     *
     * Not so after a start-over, for a clean row whose copy changed on Proton since its create (2.2.10, R13-CON-2): that
     * download wrote over the same row what only the phone had, an edit one of the user's rules held back, a post office
     * box 2.2.9 never sent, its place in a group made here. Proton's copy comes down beside it, and StartOverContacts
     * judges the row as it does every contact of before ([StartOverContacts.linksByUid]), its copy found by the UID
     * ([copiesByUid]).
     */
    private suspend fun adoptPendingCreates(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        headers: List<ContactMeta>
    ) {
        try {
            val pending = pendingCreates(account, provider)
            if (pending.isEmpty()) return
            // A few seconds between Proton's create and modify times still count as the create itself.
            val createTolerance = 5L
            val mappings = contactSyncDao.getAllByAccount(parentAccountName)
            val mappedRaw = mappings.mapNotNullTo(HashSet()) { it.androidRawContactId }
            val mappedProton = mappings.mapTo(HashSet()) { it.protonContactId }
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            val startOver = prefs.getBoolean(SyncPreferences.startOverContactsKey(parentAccountName), false)
            var adopted = 0
            for (header in headers) {
                if (header.id in mappedProton) continue
                val row = pending[header.uid] ?: continue
                val rawId = row.rawId
                if (rawId in mappedRaw) continue
                val created = header.modifyTime - header.createTime <= createTolerance
                if (!StartOverContacts.linksByUid(startOver, row.clean, changedSinceCreate = !created)) continue
                contactSyncDao.upsert(
                    ContactSyncEntity(
                        accountName = parentAccountName,
                        protonContactId = header.id,
                        androidRawContactId = rawId,
                        // The create time, not the modify time, when the copy on Proton was changed after
                        // it was created (say, on the web while the reply was lost). With the modify time
                        // that edit looked already applied: no download, no conflict, and the phone's
                        // version then overwrote it on upload. With the create time a clean row downloads
                        // the edit and a row with pending changes raises the usual conflict prompt.
                        lastModified = if (created) header.modifyTime else header.createTime
                    )
                )
                mappedRaw.add(rawId)
                ContactUploadRefusals.forget(prefs, parentAccountName, rawId)
                adopted++
            }
            if (adopted > 0) {
                SyncLog.i(TAG, "Linked $adopted contact(s) created on this phone to the copy Proton already had; a lost reply had left them pending")
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not check pending contacts against Proton: ${e.javaClass.simpleName}")
        }
    }

    /** A raw contact made on this phone, by its [rawId], with the UID its upload gave it; [clean]: no edit or deletion waits. */
    private class PendingCreate(val rawId: Long, val clean: Boolean)

    /**
     * The account's raw contacts that carry the UID an upload gave them ([pendingCreateUid]), by that UID: live ones, and
     * those deleted on the phone whose deletion is still pending (linked, the upload sends that deletion to Proton; unlinked,
     * Proton's copy came back). Non-suspend, off [adoptPendingCreates].
     */
    private fun pendingCreates(account: Account, provider: ContentProviderClient): Map<String, PendingCreate> {
        val pending = HashMap<String, PendingCreate>()
        provider.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(ContactsContract.RawContacts._ID, ContactsContract.RawContacts.SYNC1, ContactsContract.RawContacts.DIRTY),
            "${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND ${ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND " +
                "(${ContactsContract.RawContacts.DELETED} = 0 OR ${ContactsContract.RawContacts.DIRTY} = 1) AND " +
                "${ContactsContract.RawContacts.SYNC1} IS NOT NULL",
            arrayOf(account.name, account.type),
            null
        )?.use { c -> while (c.moveToNext()) c.getString(1)?.let { uid -> pending[uid] = PendingCreate(c.getLong(0), c.getInt(2) == 0) } }
        return pending
    }

    /**
     * Of each contact made on this phone ([pendingCreates]) that Proton lists by its UID, the raw contact that copy came down as
     * ([mappings]), where that is another one: as after a start-over, for one [adoptPendingCreates] did not link
     * (StartOverContacts.linksByUid). Non-suspend, off [sweepOrphanedLocalContacts].
     */
    private fun copiesByUid(account: Account, provider: ContentProviderClient, mappings: List<ContactSyncEntity>): Map<Long, Long> {
        val made = pendingCreates(account, provider)
        val rawIds = mappings.associate { it.protonContactId to it.androidRawContactId }
        val copies = HashMap<Long, Long>()
        for ((protonId, uid) in runNotes?.listedWith(made.keys).orEmpty()) {
            val own = made[uid]?.rawId ?: continue
            val copy = rawIds[protonId] ?: continue
            if (copy != own) copies[own] = copy
        }
        return copies
    }

    /**
     * A downloaded card [ContactsMapper.writeContact] could not store.
     *
     * When Proton's copy has not changed since the phone's was written, the fetch was only a re-judge (the
     * contact filter rules or the name setting changed): the phone already has the current version, so the
     * judgement is recorded as the no-write re-judge does and nothing is held. Holding it would call the
     * phone's copy outdated and freeze the stale verdict until the contact changed.
     *
     * Otherwise the contact is held (see [ContactDownloadHolds]) and true returned. A mapping naming a row
     * that is gone, or not this account's, is unlinked first, so the hold ("not on this phone") matches it
     * next sync instead of the contact being fetched and reported again on every sync.
     */
    private suspend fun handleTooLargeContact(
        parentAccountName: String,
        contactMeta: ContactMeta,
        existing: ContactSyncEntity?,
        onPhone: Boolean,
        outcome: ContactsMapper.WriteOutcome.TooLarge,
        filterSession: me.proton.sync.contacts.filter.ContactFilterSession?,
        vCard: VCard,
    ): Boolean {
        val sizes = "${outcome.totalBytes / 1024} KB, largest field ${outcome.largestRowBytes / 1024} KB"
        if (onPhone && existing != null && existing.lastModified >= contactMeta.modifyTime) {
            contactSyncDao.upsert(
                existing.copy(
                    // Proton's own time, for a record an older version left some seconds ahead of it. One further ahead has
                    // been settled by the card (lookAgain): here only when the phone holds all of it, and held below when it
                    // does not (R10-REV-9).
                    lastModified = contactMeta.modifyTime,
                    syncTag = filterSession?.takeIf { it.applies }?.tagFor(
                        me.proton.sync.contacts.filter.RuleAction.SYNC,
                        contactMeta.labelIds ?: emptyList(),
                        contactMeta.name,
                        contactMeta.size.toLong(),
                    ) ?: existing.syncTag,
                ).withNamesOf(vCard)
            )
            SyncLog.d(TAG, "Contact ${contactMeta.id} is unchanged on Proton but too large to rewrite ($sizes); the phone keeps it as it is")
            return false
        }
        if (!onPhone && existing?.androidRawContactId != null) {
            contactSyncDao.upsert(existing.copy(androidRawContactId = null))
        }
        ContactDownloadHolds.hold(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context),
            parentAccountName,
            ContactDownloadHolds.Hold(contactMeta.id, contactMeta.modifyTime, onPhone)
        )
        SyncLog.w(
            TAG,
            "Contact ${contactMeta.id} is too large for this phone's contacts storage ($sizes): " +
                (if (onPhone) "the phone keeps its older version" else "not written") +
                "; skipped until it changes on Proton"
        )
        return true
    }

    /**
     * Remove new contacts a download left half-written (see [ContactsMapper.PARTIAL_WRITE_MARKER]): the
     * write failed and so did removing it. Hard-deleted as the sync adapter, so nothing goes to Proton; the
     * contact itself comes down again in this sync, since it never got a mapping.
     */
    private fun purgePartialWrites(account: Account, provider: ContentProviderClient) {
        try {
            val removed = provider.delete(
                SyncUtils.asCallerSyncAdapter(ContactsContract.RawContacts.CONTENT_URI, account),
                "${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND ${ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND " +
                    "${ContactsContract.RawContacts.SYNC4} = ?",
                arrayOf(account.name, account.type, ContactsMapper.PARTIAL_WRITE_MARKER)
            )
            if (removed > 0) SyncLog.i(TAG, "Removed $removed half-written contact(s) left by an earlier download")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not remove half-written contacts: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Forget holds for contacts gone from Proton, then tell the user about the rest: a notification
     * naming every contact still too large, posted when this sync held a new one and brought up to date
     * while still shown when the list changed, withdrawn once none is left. Posted again after an account
     * rename took it down while it showed (ContactNoticeReposts). Names come from Proton's contact list and
     * appear in the notification only.
     */
    private fun reportTooLargeContacts(
        parentAccountName: String,
        allContacts: List<ContactMeta>,
        newlyHeld: Collection<String>,
        heldAtStart: Set<String>,
    ) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val metaById = allContacts.associateBy { it.id }
        ContactDownloadHolds.retain(prefs, parentAccountName) { it in metaById }
        val holds = ContactDownloadHolds.all(prefs, parentAccountName)
        val repost = ContactNoticeReposts.isMarked(prefs, parentAccountName, ContactNoticeReposts.Notice.TOO_LARGE)
        val notice = ContactNoticeReposts.tooLarge(holds.isNotEmpty(), newlyHeld.isNotEmpty(), holds.keys != heldAtStart, repost) {
            SyncNotificationHelper.isContactsTooLargeShown(context, parentAccountName)
        }
        if (notice == ContactDeletionFailures.Notice.CANCEL) {
            SyncNotificationHelper.cancelContactsTooLarge(context, parentAccountName)
        } else if (notice == ContactDeletionFailures.Notice.POST) {
            SyncNotificationHelper.notifyContactsTooLarge(
                context, parentAccountName,
                holds.values.map { hold ->
                    metaById[hold.protonId]?.name to context.getString(
                        if (hold.onPhone) me.proton.sync.R.string.notification_contacts_too_large_outdated
                        else me.proton.sync.R.string.notification_contacts_too_large_missing
                    )
                }
            )
        }
        if (repost) ContactNoticeReposts.clear(prefs, parentAccountName, ContactNoticeReposts.Notice.TOO_LARGE)
    }

    /** A raw contact's display name for the user-facing notification only; never logged. */
    private fun displayNameOf(provider: ContentProviderClient, rawContactId: Long): String? = try {
        provider.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME),
            "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(rawContactId.toString(), ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE),
            null
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (e: Exception) {
        null
    }

    /**
     * Gives the phone's addresses the vCard groups Proton's copy ties their pinned keys and encryption settings to, and
     * answers the groups the upload's addresses hold: [preserveServerOnlyProperties] carries KEY and X-PM-* only for those.
     * Off that suspend function (2.2.10, B-120 review F3, which added to it), as it suspends nowhere.
     */
    private fun alignAddressGroups(vCard: VCard, serverCard: VCard, protonContactId: String): Set<String> {
        // These properties are bound to one address by their vCard group: Proton stores
        // "item1.EMAIL" alongside "item1.X-PM-ENCRYPT", and the group is the only thing tying the
        // setting to the address. addExtendedProperty(name, value) makes an ungrouped property, so
        // copying them that way detached every per-address preference from its address, which is
        // the loss preserveServerOnlyProperties was added to prevent. The group is carried across, and the local
        // Email carrying the same address is given the same group so the pairing survives the
        // renumbering that ContactDecryptor.addItemGroups would otherwise do by position. One of Proton's to one of the
        // phone's ([addressGroups]).
        val proton = addressGroups(vCard.emails.map { it.value }, serverCard.emails.map { it.value to it.group })
        vCard.emails.forEachIndexed { i, email -> proton[i]?.let { email.group = it } }
        val groups = withoutGroupCollisions(vCard.emails.map { it.group })
        vCard.emails.forEachIndexed { i, email ->
            if (email.group != groups[i]) {
                SyncLog.i(TAG, "An address of $protonContactId shared a group with another; it gets one of its own")
                email.group = groups[i]
            }
        }
        return vCard.emails.mapNotNull { it.group }.toSet()
    }

    /**
     * The text of Proton's copy of contact [protonContactId] that its phone edit is built on ([preserveServerOnlyProperties]),
     * as the owner decided on 2026-12-19 for B-120 ("Leave those keys out"; ContactCardSignature.keyFieldsUse): with every
     * pinned key and encryption setting when each card that holds some verified (a signed card versions up to 2.2.7 signed
     * included, ContactCardSignature.keyFieldsVerdict); without those of a card that failed its signature check (no user
     * key verifies it with every user key of the account loaded, or no signature covers it), which this upload would
     * otherwise sign with the primary user key for Proton Mail to use without asking, while it uses none of them as long as
     * that card fails; and when such a card could not be checked (no user key open, its signature dated after this phone's
     * clock, or a user key of the account missing here that may be the one that signed: SyncUtils.userKeysIncomplete, the
     * address keys sign no card), nothing is dropped: the edit waits for a sync that can check it, as an edit waits for a
     * missing key ([ServerCardUnavailable], transient: the run fails, no strike, the key cache is read again). Logged by
     * the contact's id, once per upload. Non-suspend, off preserveServerOnlyProperties.
     */
    private fun keyFieldsToCarry(accountName: String, protonContactId: String, read: ContactDecryptor.ReadCards): String {
        val userKeysIncomplete = SyncUtils.userKeysIncomplete(accountName)
        return when (ContactCardSignature.keyFieldsUse(read.keyFieldCards.map { it.second }, userKeysIncomplete)) {
            ContactCardSignature.KeyFieldsUse.CARRY -> read.vCard
            ContactCardSignature.KeyFieldsUse.LEAVE_OUT -> {
                SyncLog.w(TAG, ContactCardSignature.leftOutLine(protonContactId, read.keyFieldCards))
                read.vouchedVCard
            }
            ContactCardSignature.KeyFieldsUse.WAIT -> {
                SyncUtils.invalidateKeyCache(accountName)
                throw ServerCardUnavailable(ContactCardSignature.waitReason(protonContactId, userKeysIncomplete), transient = true)
            }
        }
    }

    /**
     * Copies back the properties Proton keeps and this app has no home for on Android.
     *
     * An upload replaces the contact's whole card set with one rebuilt from provider rows, and the
     * provider has nowhere to put a pinned PGP key or a per-contact encryption preference. So
     * changing a phone number on the handset silently stripped `KEY` and every `X-PM-*` from the
     * card, and Proton Mail stopped encrypting to that person. Nothing said so, on either side.
     *
     * Fetched per contact rather than cached: this runs only for contacts with a local edit, and a
     * stale copy of somebody's encryption settings is worse than an extra request. The same fetch
     * gives the card the UID Proton stores for the contact ([uploadUidFor]).
     */
    private suspend fun preserveServerOnlyProperties(
        vCard: VCard,
        accountName: String,
        protonContactId: String,
        /** The display name the last download gave the phone (mapping.serverFn); see [applyDisplayNameOrder]. */
        recordedServerFn: String?,
        /** The phone copy the edit is made on, which takes what the step after the upload needs ([keepProtonsForms]). */
        phone: PhoneCopy,
    ) {
        val (storedUid, serverCard, trimmedCard) = try {
            val detail = listedCopy(protonContactId, apiClient.getContact(accountName, protonContactId))
            val read = contactDecryptor.readCards(accountName, protonContactId, detail.cards)
            phone.addressLabels = detail.contactEmails.orEmpty().map { it.email to it.labelIds.orEmpty().toSet() }
            serverCopyOf(accountName, protonContactId, detail.uid, read)
        } catch (e: ServerCardUnavailable) {
            if (e.newer) recordAtMostListed(accountName, protonContactId)
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not skippable. Carrying on would upload a card with no KEY and no X-PM-*, which is
            // exactly the loss this function exists to prevent, just triggered by a dropped
            // connection instead of by design. The contact waits for a sync that can read it.
            // Through 2.2.9 every such failure went to the loop as "keys unusable", which held the
            // edit with a log line only (2.2.10: serverCopyUnreadable says what it was).
            throw serverCopyUnreadable(accountName, protonContactId, e)
        }
        vCard.uid = ezvcard.property.Uid(uploadUidFor(storedUid, serverCard.uid?.value))
        keepProtonsForms(vCard, serverCard, trimmedCard, recordedServerFn, protonContactId, phone)
        val unread = unreadNumbersToCarry(
            serverCard.telephoneNumbers, vCard.telephoneNumbers.mapNotNull { ContactsMapper.phoneNumberOf(it) }.toSet(), phone.emptyNumbers
        )
        if (unread.isNotEmpty()) {
            unread.forEach { vCard.addTelephoneNumber(it) }
            SyncLog.i(TAG, "Kept ${unread.size} phone number(s) of $protonContactId that reached this phone empty")
        }
        val liveGroups = alignAddressGroups(vCard, serverCard, protonContactId)

        for (key in serverCard.keys) {
            // An orphaned pin is worse than none: it would claim to encrypt to an address the
            // contact no longer has, or with renumbering, to somebody else's.
            if (key.group.isNullOrEmpty() || key.group in liveGroups) vCard.addKey(key)
            else SyncLog.w(TAG, "Dropping a pinned key whose address is gone for $protonContactId")
        }
        for (property in serverCard.extendedProperties) {
            val name = property.propertyName?.uppercase().orEmpty()
            // X-PM-* are Proton's own per-address settings. Everything else here is a custom field
            // some other client wrote, which this app has no column for and therefore cannot have
            // read off the phone; the three X- names the upload builder writes itself are excluded
            // so the server copy cannot overwrite what the phone just said.
            val ours = name.startsWith("X-PM-") ||
                name.startsWith("X-PHONETIC-") || name == "X-ABDATE" || name == "X-SIP"
            if (!ours && name.isNotEmpty()) {
                // Whole, its parameters too since 2.2.10: an X-SOCIALPROFILE without its TYPE names no service.
                vCard.addProperty(property.copy())
                continue
            }
            if (!name.startsWith("X-PM-")) continue
            if (!property.group.isNullOrEmpty() && property.group !in liveGroups) {
                SyncLog.w(TAG, "Dropping $name whose address is gone for $protonContactId")
                continue
            }
            val copy = vCard.addExtendedProperty(property.propertyName, property.value)
            copy.group = property.group
        }

        // Standard properties this app has no column for. The upload rebuilds the card from Android
        // rows, so anything it cannot represent simply was not there to write, and the upload
        // replaced the whole card: an IMPP handle, a GENDER, a LANG, a TZ entered in Proton's web
        // client was destroyed by an unrelated phone-side edit, silently and on the first sync
        // after it. Carried by exclusion rather than by a list of names, so a property nobody has
        // thought of yet survives too. The managed set below is what the upload builder writes;
        // re-adding any of those would resurrect the very rows the user just deleted. Those of them
        // the phone never showed (a second TITLE, ROLE, ORG, NICKNAME or PHOTO, a date it cannot
        // write) are put back by keepProtonsForms (2.2.10), not here.
        val managed = setOf(
            ezvcard.property.FormattedName::class.java,
            ezvcard.property.StructuredName::class.java,
            ezvcard.property.Email::class.java,
            ezvcard.property.Telephone::class.java,
            ezvcard.property.Address::class.java,
            ezvcard.property.Url::class.java,
            ezvcard.property.Note::class.java,
            ezvcard.property.Title::class.java,
            ezvcard.property.Role::class.java,
            ezvcard.property.Photo::class.java,
            ezvcard.property.Organization::class.java,
            ezvcard.property.Nickname::class.java,
            ezvcard.property.Birthday::class.java,
            ezvcard.property.Anniversary::class.java,
            ezvcard.property.Categories::class.java,
            ezvcard.property.Related::class.java,
            ezvcard.property.Uid::class.java,
            ezvcard.property.Key::class.java,
            ezvcard.property.ProductId::class.java,
            ezvcard.property.Revision::class.java,
            ezvcard.property.RawProperty::class.java,
        )
        var carried = 0
        for (property in serverCard.properties) {
            if (property.javaClass in managed) continue
            vCard.addProperty(property)
            carried++
        }
        if (carried > 0) {
            SyncLog.i(TAG, "Carried $carried unmapped server properties for $protonContactId")
        }
    }

    /**
     * The contact in Proton's answer [response] to an edit's read of contact [protonContactId], which the upload replaces.
     * A refused or empty reply is no more skippable than an exception: going on without it uploaded the card without KEY and
     * X-PM-*, and would lose the UID too ([serverCardRefused]). Nor is a copy newer than the one this run listed (2.2.10,
     * R10-REV-1): somebody changed it on Proton while the run worked, minutes in a large upload, and through 2.2.9 the edit
     * replaced that change unasked. The edit waits ([holdEditOfUnreadableCopy]), and the next sync asks which to keep. A
     * change that reaches Proton between this read and the update that follows it is still replaced: Proton's API takes no
     * condition with an update. Non-suspend, off preserveServerOnlyProperties.
     */
    private fun listedCopy(protonContactId: String, response: retrofit2.Response<ContactDetailResponse>): ContactDetail {
        val detail = response.body()?.contact ?: throw serverCardRefused(protonContactId, response)
        if (runNotes?.changedSinceListed(protonContactId, detail.modifyTime) == true) {
            throw ServerCardUnavailable("Contact $protonContactId changed on Proton after this sync listed it", transient = false, newer = true)
        }
        return detail
    }

    /**
     * Proton's copy of a contact as an edit's upload reads it ([serverCopyOf]): the [uid] Proton stores for it, its [card],
     * and [trimmed], the same cards as a download read them until 2.2.10 (ContactDecryptor.trimmedReading), null where that
     * reads the same.
     */
    private data class ServerCopy(val uid: String?, val card: VCard, val trimmed: VCard?) {
        /** Never the contact's fields (B-117): the cards hold its name, addresses and notes. */
        override fun toString(): String = "ServerCopy(uid=$uid)"
    }

    /** A merged card's text as every reader of Proton's copy reads it (VCardText.read), null when it holds none. */
    private fun parsedCard(text: String): VCard? = VCardText.read(text)

    /**
     * [read], Proton's copy of contact [protonContactId] whose stored UID is [uid], as [preserveServerOnlyProperties] builds
     * the edit's upload on it (non-suspend, off that function): the card without the KEY and X-PM-* of a card that failed
     * its signature check, and none at all while one could not be checked (2.2.10, B-120, the owner's "Leave those keys
     * out"; [keyFieldsToCarry]), and the card as read before 2.2.10, whose texts alone are read
     * (ProtonFieldForms.restoreTrimmed; a reading that fails costs only that).
     */
    private fun serverCopyOf(accountName: String, protonContactId: String, uid: String?, read: ContactDecryptor.ReadCards): ServerCopy {
        val card = parsedCard(keyFieldsToCarry(accountName, protonContactId, read))
            ?: throw ServerCardUnavailable("Proton's copy of contact $protonContactId has no readable card", transient = false)
        val trimmed = try {
            read.trimmedVCard()?.let(::parsedCard)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read contact $protonContactId as versions before 2.2.10 did (${e.javaClass.simpleName})")
            null
        }
        return ServerCopy(uid, card, trimmed)
    }

    /**
     * What an upload keeps of Proton's own copy [serverCard] where the phone changed nothing (ProtonFieldForms.keepAll,
     * 2.2.10; non-suspend, off preserveServerOnlyProperties), [trimmedCard] being that copy as downloads up to 2.2.9 read
     * it. [phone] takes what the step after the upload needs ([settleUpload]). Logged by the contact's id and counts only.
     */
    private fun keepProtonsForms(
        vCard: VCard,
        serverCard: VCard,
        trimmedCard: VCard?,
        recordedServerFn: String?,
        protonContactId: String,
        phone: PhoneCopy,
    ) {
        val kept = ProtonFieldForms.keepAll(vCard, serverCard, trimmedCard, phone, recordedServerFn, phone.names.nicknameLayout, ContactsMapper::isShowable, PhotoLikeness::samePicture)
        if (kept.texts > 0) SyncLog.i(TAG, "Kept Proton's text of ${kept.texts} field(s) of $protonContactId that a version before 2.2.10 cut on the way to this phone")
        if (kept.otherNames > 0) SyncLog.d(TAG, "Kept ${kept.otherNames} other display name(s) from Proton")
        if (kept.forms > 0) SyncLog.d(TAG, "Kept Proton's form of ${kept.forms} field(s) of $protonContactId the phone did not change")
        if (kept.listed > 0) SyncLog.d(TAG, "Kept ${kept.listed} job title(s), role(s), organisation(s), nickname(s) and photo(s) of $protonContactId as Proton has them")
        if (kept.notDownloaded > 0) SyncLog.d(TAG, "Kept ${kept.notDownloaded} SIP address(es) and date(s) of $protonContactId that never reached this phone")
    }

    /**
     * Once per account: the EXCLUDE verdicts recorded under 2.2.7's reading of phone numbers are judged again (B-107),
     * where the rules read phone numbers (FilterTag.readsPhoneNumbers). Since 2.2.8 a number Proton holds as a tel: URI
     * counts (B-100), so "no phone number" could have excluded a contact that has one: off the phone, its exclusion
     * stood until Proton's copy changed; on the phone, it was held for removal. Only those verdicts go (each such contact
     * is fetched and judged once), never the address book's.
     */
    private suspend fun rejudgeExclusionsAfterNumberFix(parentAccountName: String) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val key = SyncPreferences.filterTelUriRejudgedKey(parentAccountName)
        if (prefs.getBoolean(key, false)) return
        val rules = me.proton.sync.contacts.filter.ContactFilterStore.load(context, parentAccountName)
        if (me.proton.sync.contacts.filter.FilterTag.readsPhoneNumbers(rules)) {
            val n = contactSyncDao.clearExcludeTags(parentAccountName)
            SyncLog.i(TAG, "Contact filter: $n exclusion(s) of $parentAccountName judged again, as a phone number written as a tel: link counts now")
        }
        prefs.edit().putBoolean(key, true).apply()
    }

    /**
     * [rejudgeExclusionsAfterNumberFix] for the rules that read addresses (2.2.11, B-125): since 2.2.10 an address an iCloud file
     * brought, which Proton web keeps as one list (WebAddress), has its parts, and read as empty before, so "no address" can have
     * left out a contact that has one.
     */
    private suspend fun rejudgeExclusionsAfterAddressFix(parentAccountName: String) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        // 2.2.12: a company web keeps as one list has its parts (WebOrganization), so "Acme" can have left out "Acme,Sales".
        val company = SyncPreferences.filterCompanyRejudgedKey(parentAccountName)
        if (!prefs.getBoolean(company, false)) {
            if (me.proton.sync.contacts.filter.FilterTag.readsCompanies(me.proton.sync.contacts.filter.ContactFilterStore.load(context, parentAccountName))) contactSyncDao.clearExcludeTags(parentAccountName)
            prefs.edit().putBoolean(company, true).apply()
        }
        val key = SyncPreferences.filterAddressRejudgedKey(parentAccountName)
        if (prefs.getBoolean(key, false)) return
        if (me.proton.sync.contacts.filter.FilterTag.readsAddresses(me.proton.sync.contacts.filter.ContactFilterStore.load(context, parentAccountName))) {
            val n = contactSyncDao.clearExcludeTags(parentAccountName)
            SyncLog.i(TAG, "Contact filter: $n exclusion(s) of $parentAccountName judged again, as an imported address counts now")
        }
        prefs.edit().putBoolean(key, true).apply()
    }

    /**
     * The contacts whose groups Proton lists differently from when the phone last took Proton's copy (B-110), so this
     * sync fetches and rewrites them. Proton web puts a contact into a group, or takes it out, by labelling its
     * addresses, and leaves the contact's ModifyTime and Size as they were (checked 2026-12-10), so the download, which
     * compares ModifyTime, never brought such a change to the phone. Compared with the list recorded at that download
     * or upload (ContactSyncEntity.serverLabels, [labelsAfterUpload]), never with the phone's group rows, which would undo
     * a group Proton cannot hold or a change an upload rule keeps off Proton. A contact without a record (from before 2.2.8,
     * uploaded by a version before 2.2.10, or by an upload whose answer did not say) takes the header's list here without a
     * fetch. One with an unsent edit is not fetched: the change goes into its rows ([takeWebsGroups]). Nothing when the labels
     * could not be read this sync. One a contact rule holds for the user's answer is among them at every sync, and fetched
     * only once the answer is "Keep on phone" ([judgeHeaderFilter]).
     */
    private suspend fun contactsWithGroupDrift(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        allContacts: List<ContactMeta>,
        existingMappings: Map<String, me.proton.sync.db.entities.ContactSyncEntity>,
        dirtyRawContactIds: Set<Long>,
        labels: ContactLabels,
        /** Gets the edited contacts whose group change could not be written, before the upload ([prepareForUpload]). */
        unwritten: MutableSet<String>? = null,
        listedNow: Set<String>? = null,
    ): Set<String> {
        giveBackGroups(account, parentAccountName, provider, existingMappings, allContacts, dirtyRawContactIds, labels, unwritten)
        // A Local to Remote full re-sync sends every contact as the phone has it, its groups included.
        val phoneWins = FullResyncRuns.open(context, parentAccountName, FullResyncRecord.TYPE_CONTACTS, TAG)?.localToRemote == true
        if (!labels.fetched) {
            // Without Proton's groups nothing can be taken over, and sent now an edit would undo the group web changed (2.2.11).
            if (!phoneWins) for (meta in allContacts) {
                val mapping = existingMappings[meta.id] ?: continue
                val edited = mapping.androidRawContactId?.let { it in dirtyRawContactIds } == true
                if (groupDrift(labelKey(meta.labelIds), mapping.serverLabels, edited) == GroupDrift.MERGE) unwritten?.add(meta.id)
            }
            return emptySet()
        }
        val drifted = HashSet<String>()
        var adopted = 0
        var merged = 0
        for (meta in allContacts) {
            val mapping = existingMappings[meta.id] ?: continue
            val raw = mapping.androidRawContactId ?: continue
            val key = labelKey(meta.labelIds)
            when (groupDrift(key, mapping.serverLabels, edited = raw in dirtyRawContactIds)) {
                GroupDrift.ADOPT -> {
                    contactSyncDao.setServerLabels(parentAccountName, meta.id, key)
                    adopted++
                }
                GroupDrift.FETCH -> drifted += meta.id
                // One whose last update Proton may have taken, which could not be asked yet (takeLostAnswers), has an old record, against
                // which its own change reads as one of web's: it waits for that. Not one whose update never got there, as Proton's copy is
                // no newer than the record then.
                GroupDrift.MERGE -> if (mapping.sentCards != null && mapping.lastModified < meta.modifyTime && !phoneWins) unwritten?.add(meta.id)
                    else if (!phoneWins) when (takeWebsGroups(account, provider, raw, meta.labelIds, mapping.serverLabels, labels, listedNow)) {
                    true -> { contactSyncDao.setServerLabels(parentAccountName, meta.id, key); merged++ }
                    false -> unwritten?.add(meta.id)
                    // One of web's groups is new since this run read them: the edit waits for the next, which makes it. One Proton does
                    // not list holds nothing (takeWebsGroups).
                    null -> unwritten?.add(meta.id)
                }
                GroupDrift.NONE -> Unit
            }
        }
        if (adopted > 0) SyncLog.d(TAG, "Recorded Proton's groups of $adopted contact(s)")
        if (merged > 0) SyncLog.i(TAG, "Took the group changes made on Proton for $merged contact(s) whose edit on this phone waits to be sent")
        return drifted
    }

    /**
     * Once per account (SyncPreferences.contactGroupsGivenBackKey, 2.2.11): the contacts that lack groups on the phone, since the
     * account was renamed or since they were put into them in Proton web under 2.2.7 or older (ContactGroupLinks.missingGroups), get
     * them, or the next edit of each would take it out of those groups on Proton. Straight into the rows, of one with an unsent edit too: a mark for a download would leave a contact edited
     * before that download without them. As the sync adapter, so none reads as edited. Done once every contact has its groups; until
     * then, and while the phone's groups or Proton's cannot be read, each sync looks again, and an edit of such a contact waits
     * ([unwritten], which only the look before the upload has: that one sees the edited contacts alone). Non-suspend.
     */
    private fun giveBackGroups(
        account: Account, parentAccountName: String, provider: ContentProviderClient,
        mappings: Map<String, me.proton.sync.db.entities.ContactSyncEntity>, headers: List<ContactMeta>, edited: Set<Long>, labels: ContactLabels,
        unwritten: MutableSet<String>?
    ) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val key = SyncPreferences.contactGroupsGivenBackKey(parentAccountName)
        if (prefs.getBoolean(key, false)) return
        val memberships = ContactGroupRows.allMemberships(provider, account)
        val rows = ContactGroupRows.allRowIds(provider)
        if (memberships == null || rows == null) {
            unwritten?.addAll(mappings.keys)
            return
        }
        val phone = PhoneCopyStore(provider, account)
        val listed = headers.associate { it.id to labelKey(it.labelIds) }
        val mayDiffer = StartOverContacts.holdsEdits(me.proton.sync.contacts.filter.ContactFilterStore.load(context, parentAccountName))
        val unmade = labels.names.keys - labels.groupRowIds.keys - labels.groupless
        var given = 0
        var whole = labels.fetched
        for ((id, mapping) in mappings) {
            val raw = mapping.androidRawContactId ?: continue
            val memberOf = memberships[raw].orEmpty()
            if (!labels.fetched) {
                if (memberOf.any { it !in rows }) unwritten?.add(id)
                continue
            }
            val back = ContactGroupLinks.missingGroups(
                mapping.serverLabels, listed[id], labels.groupRowIds, unmade, memberOf, rows, edited = raw in edited, mayDiffer = mayDiffer
            ) ?: continue
            // What an edit made while this writes is told by (PhoneCopyStore.settleGroups).
            val before = if (raw in edited) null else phone.rows(raw)
            // All of its groups or none: with some of them back the user could take it out of one again before the rest came.
            if (back.whole && ContactGroupRows.changeMemberships(provider, account, raw, back.add.toList(), back.remove.toList(), onlyClean = raw !in edited)) {
                // Where the phone marks a contact as edited for a row the sync adapter added (PhoneCopyStore.clearOwnMark) the mark goes.
                if (raw !in edited) phone.settleGroups(raw, before, back.add, back.remove)
                given++
                continue
            }
            whole = false
            unwritten?.add(id)
        }
        if (whole && unwritten == null) prefs.edit().putBoolean(key, true).apply()
        if (given > 0) SyncLog.i(TAG, "$given contact(s) of $parentAccountName are back in groups they lacked on this phone (the account renamed, or put into them in Proton web under 2.2.7 or older)")
    }

    /**
     * Writes the group change made on Proton ([labelIds] now, [recorded] before) into the phone's rows of [rawContactId], whose
     * unsent edit then goes up with it (ContactGroupLinks.websChange; 2.2.11, B-125). As the sync adapter, so the edit stays one
     * edit. False where the provider fails, null where a group has none on the phone this sync. Non-suspend.
     */
    private fun takeWebsGroups(
        account: Account, provider: ContentProviderClient, rawContactId: Long, labelIds: List<String>?, recorded: String?, labels: ContactLabels,
        /** The labels Proton lists by now: another one the contact names never gets a group. Null when not known. */
        listedNow: Set<String>?
    ): Boolean? {
        val memberOf = ContactGroupRows.groupsOf(provider, account, rawContactId) ?: return false
        val never = labels.groupless + (if (listedNow == null) emptySet() else labelIds.orEmpty().filter { it !in listedNow })
        val change = ContactGroupLinks.websChange(labelIds, recorded, labels.groupRowIds, never, memberOf) ?: return null
        return ContactGroupRows.changeMemberships(provider, account, rawContactId, add = change.add, remove = change.remove)
    }

    /** Records [contactMeta]'s groups as Proton listed them this sync, for a contact the phone just took (B-110). */
    private suspend fun recordServerLabels(parentAccountName: String, contactMeta: ContactMeta) {
        try {
            contactSyncDao.setServerLabels(parentAccountName, contactMeta.id, labelKey(contactMeta.labelIds))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not record the groups of ${contactMeta.id} (${e.javaClass.simpleName})")
        }
    }

    /**
     * The phone copy of raw contact [rawContactId] once Proton took the update built on it (PhoneCopyStore.settle,
     * 2.2.10; non-suspend, off uploadModifiedContact): its edit cleared, its rows made whole and marked, all in one
     * step. One edited on the phone while the update ran keeps that edit for the next sync.
     */
    private fun settleUpload(provider: ContentProviderClient, account: Account, rawContactId: Long, phone: PhoneCopy) {
        if (!PhoneCopyStore(provider, account).settle(rawContactId, phone)) keepLaterEdit(rawContactId)
    }

    /** [settleUpload] for a new contact Proton created (flushBatchCreate; non-suspend, off it). */
    private fun createdOnProton(provider: ContentProviderClient, account: Account, rawContactId: Long) {
        if (!PhoneCopyStore(provider, account).settleCreate(rawContactId)) keepLaterEdit(rawContactId)
    }

    /**
     * An edit made on the phone while its contact's upload ran stays pending. Through 2.2.9 it was cleared with the edit that
     * was sent, and never reached Proton. The sync Android starts for it is then no echo of this run (ContactsRunNotes,
     * [isRedundantFollowUp]), though the phone looks to that sync as this run left it.
     */
    private fun keepLaterEdit(rawContactId: Long) {
        runNotes?.foundEdited(rawContactId)
        SyncLog.i(TAG, "Raw contact $rawContactId was changed on the phone while its upload ran; that change goes up with the next sync")
    }

    /**
     * What the one-time look of the re-sign pass leaves of B-100: the contacts whose phone copy has a phone row without
     * a number. Through 2.2.7 a number Proton holds as a tel: URI (`TEL;VALUE=uri:tel:...`, as vCard files other apps
     * export write it) came down as such a row (ContactsMapper.phoneNumberOf reads it since). The look fills those rows
     * from the cards it reads anyway (LegacyPhoneCopies); this does it for an account whose look is not made, for want
     * of a user key say, from Proton's copy of each, a few at a time and each once per process. In place, and only
     * while no edit waits: 2.2.8 and 2.2.9 set their sync record back to "never downloaded" at the start of a sync, so
     * that it downloaded them again, and when that download did not come through, the next phone edit was taken for one
     * on both sides (R8C-REV-6).
     */
    private suspend fun fillEmptyNumbers(accountName: String, phone: PhoneCopyStore) {
        var filled = 0
        // As a sequence, so that only those this run takes count as tried.
        val untried = phone.withEmptyNumbers().asSequence().filter { emptyNumbersTried.add("$accountName|$it") }
        for (rawId in untried.take(MAX_FILLED_PER_RUN).toList()) {
            try {
                val mapping = contactSyncDao.getByAndroidId(accountName, rawId) ?: continue
                val detail = apiClient.getContact(accountName, mapping.protonContactId).body()?.contact ?: continue
                val read = contactDecryptor.readCards(accountName, mapping.protonContactId, detail.cards)
                val server = parsedCard(read.vCard) ?: continue
                val completion = LegacyPhoneCopies.repairWithNames(phone, mapping, server, read.trimmedVCard()?.let(::parsedCard)) { contactSyncDao.upsert(it) }
                if (completion?.short == true) filled++
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not fill the phone rows without a number of raw contact $rawId (${e.javaClass.simpleName})")
            }
        }
        if (filled > 0) SyncLog.i(TAG, "Filled in the phone number(s) of $filled contact(s) that reached this phone empty (B-100)")
    }

    /**
     * Proton's copy of a contact could not be read, so its upload waits; [transient] ones the sync retries. [httpCode],
     * [protonCode] and [protonError]: Proton's answer to the read, where it gave one (the refused edits' notice line,
     * ContactEditRefusals, 2.2.10); null for a copy Proton gave that holds no readable card, or that does not decrypt
     * ([serverCopyUnreadable]).
     */
    private class ServerCardUnavailable(
        message: String,
        val transient: Boolean,
        val httpCode: Int? = null,
        val protonCode: Int? = null,
        val protonError: String? = null,
        /** Proton answered not found: the contact is gone from Proton (ContactEditRefusals.isGone, review finding R2-CNP-3). */
        val gone: Boolean = false,
        /** Proton's copy is a later version than the one this run listed ([listedCopy], R10-REV-1). */
        val newer: Boolean = false
    ) : Exception(message)

    /**
     * [ServerCardUnavailable] for Proton's answer [response] to the read of contact [protonContactId], which gave no
     * contact: transient when the answer is about the connection or the session (ContactUploadRefusals.isTransient, a
     * human verification included since 2.2.10). The error body is read once, here.
     */
    private fun serverCardRefused(protonContactId: String, response: retrofit2.Response<*>): ServerCardUnavailable {
        val code = response.code()
        val error = if (response.isSuccessful) null
            else me.proton.sync.api.ProtonApiError.parse(try { response.errorBody()?.string() } catch (_: Exception) { null })
        return ServerCardUnavailable(
            "Proton's copy of contact $protonContactId could not be read (HTTP $code" +
                me.proton.sync.api.ProtonApiError.format(error?.first, error?.second) + ")",
            transient = ContactUploadRefusals.isTransient(code, error?.first),
            httpCode = code,
            protonCode = error?.first,
            protonError = error?.second,
            gone = !response.isSuccessful && ContactEditRefusals.isGone(code, error?.first)
        )
    }

    /**
     * What the upload makes of [e], which the read of Proton's copy of contact [protonContactId] threw: the copy an edit is
     * built on (ContactEditRefusals.unreadableCopy, 2.2.10, the review of the refused edits). Through 2.2.9 every such
     * exception became EncryptionUnavailable, "keys unusable this run", which the upload loop only logged and skipped: a
     * dropped connection let the run report success while the edit stayed on the phone, and a card that never decrypts
     * held the edit at every sync for ever with nothing said. Now:
     *  - the connection or the device: [e] itself, which the loop's own branch fails the run with, naming its cause, as for
     *    the update's PUT;
     *  - a card that did not decrypt while a key of the account is missing: the account's keys, read again by the next sync
     *    (the key cache goes), as the download treats such a card (DecryptionFailures): the run fails, no strike;
     *  - one that did not decrypt with every key loaded, encrypted to a key the account no longer has: counted like a read
     *    Proton refused ([holdEditOfUnreadableCopy]), three failing syncs and then the lasting notice;
     *  - anything else: an error the phone did not expect, which the loop counts by B-017's rule
     *    (ContactUploadRefusals.countsLocalFailures). Wrapped, so the loop never takes it for a card that will not write.
     * Logged by id only. Non-suspend, off preserveServerOnlyProperties.
     */
    private fun serverCopyUnreadable(accountName: String, protonContactId: String, e: Exception): Exception =
        when (ContactEditRefusals.unreadableCopy(e, SyncUtils.keysIncomplete(accountName))) {
            ContactEditRefusals.UnreadableCopy.PASSING -> e
            ContactEditRefusals.UnreadableCopy.KEY_MISSING -> {
                SyncUtils.invalidateKeyCache(accountName)
                ServerCardUnavailable(
                    "Proton's copy of contact $protonContactId ${me.proton.sync.DecryptionFailures.MARKER} while a key of the account is missing",
                    transient = true
                )
            }
            ContactEditRefusals.UnreadableCopy.UNDECRYPTABLE -> ServerCardUnavailable(
                "Proton's copy of contact $protonContactId ${me.proton.sync.DecryptionFailures.MARKER} with any key of the account",
                transient = false
            )
            ContactEditRefusals.UnreadableCopy.UNEXPECTED ->
                IllegalStateException("Proton's copy of contact $protonContactId could not be read (${e.javaClass.simpleName})", e)
        }

    /**
     * Keep Proton's display name when the phone's is only Android's shortening of it.
     *
     * [stripInventedName] protects contacts Proton has NO structured name for. This protects the
     * opposite population, and the loss is quieter. Android derives a contact's display name from
     * the given and family names alone, so everything else in Proton's FN, a title, a middle name,
     * a parenthetical, a second surname, is dropped on the way to the phone and stored nowhere on
     * it: "Dr. Max Erik Mustermann" arrives as given=Max, family=Mustermann and displays as "Max
     * Mustermann". The upload takes the FN straight from that display name, so the first local edit of
     * any kind, to a phone number, to an email, replaces Proton's full name with the short one and
     * nothing puts it back. Contacts in real address books had already diverged this way. For
     * example (the names here are invented), "Ana Lopez Garcia" would show as "Ana Garcia" and
     * "Otto Normalverbraucher" as "Normalverbraucher".
     *
     * Restoring on a name mismatch alone would revert real renames, so the test is narrower: the
     * given and family still match what Proton had, no prefix, middle name or suffix has been
     * typed, and the local display name is EXACTLY the reassembly of given and family. That is the
     * signature of Android's own derivation and nothing else. A user who renames the contact
     * changes given or family; one who adds a title fills the prefix; one who types a custom
     * display name breaks the reassembly. All three still travel.
     *
     * Does nothing until the columns are known, which is every row until the backfill has run.
     */
    private fun preserveServerDisplayName(vCard: VCard, mapping: ContactSyncEntity?) {
        if (mapping == null) return
        val n = vCard.structuredName
        val restore = serverDisplayNameToRestore(
            serverHasN = mapping.serverHasN,
            serverFn = mapping.serverFn,
            serverGiven = mapping.serverGiven,
            serverFamily = mapping.serverFamily,
            localFn = vCard.formattedName?.value,
            given = n?.given,
            family = n?.family,
            extraParts = if (n == null) emptyList() else n.prefixes + n.suffixes + n.additionalNames,
        ) ?: return
        SyncLog.d(TAG, "Keeping Proton's display name for ${mapping.protonContactId}; the phone only holds Android's shortening")
        vCard.setFormattedName(restore)
    }

    /**
     * Drop a structured name Android invented rather than the user typing it.
     *
     * The contacts provider completes every name it stores: hand it a display name alone and it
     * splits a given and family out of it, so a Proton contact called `app@example.com` comes back
     * with given=`app@example`, family=`com`. Reading that straight back on upload wrote an `N` to
     * Proton that nobody had entered, and contacts on real accounts had already acquired one.
     *
     * The test is not a guess about what the split looks like, which would be fragile: it is what
     * the card said last time we read it. If Proton had no `N` and the display name has not moved
     * since, anything structured on the phone can only have come from the provider. A name the user
     * actually types changes the display name too, because the provider recomposes it, so a real
     * edit still travels.
     *
     * Does nothing when the columns are null, which is every row predating them until the backfill
     * has run. Not knowing is a reason to leave the card alone, not to rewrite it.
     */
    private fun stripInventedName(vCard: VCard, mapping: ContactSyncEntity?) {
        if (mapping?.serverHasN != 0) return
        val serverFn = mapping.serverFn?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val localFn = vCard.formattedName?.value?.trim() ?: return
        if (!hasStructuredName(vCard)) return

        // Two shapes count as "the user has not touched this name".
        //
        // The display name still matching the card is the easy one. The other is the reason this
        // needed a second look: once the provider has split a name it also rebuilds the display name
        // out of the pieces, so "app@example.com" becomes "app@example com" locally. Comparing only
        // for equality therefore skipped exactly the contacts this exists to protect, and their
        // mangled name went to Proton along with the invented surname on the next local edit.
        val n = vCard.structuredName
        val rebuilt = listOfNotNull(n?.given, n?.family)
            .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
        // Compared against the SERVER's name, not the local one. Comparing the reassembly to the
        // local display name matched almost everything: the provider composes a display name as
        // "given family", so any ordinary two-part name reassembles to exactly itself. Typing a
        // real first and last name onto one of Proton's nameless contacts therefore looked like
        // the provider's own split, and the edit was deleted and the old name put back.
        //
        // Both sides are folded to letters and digits separated by single spaces, which is what
        // the provider's split does to punctuation: "app@example.com" becomes given "app@example"
        // and family "com", and both forms fold to "app example com". A name somebody typed does
        // not fold to the old one, so it travels.
        // The fold keeps case (foldPreservingCase): the provider never changes a letter's case, so
        // a user correcting "jane doe" to "Jane Doe" does not fold onto the old name and the
        // correction travels. A case-blind fold judged it untouched, deleted the correction and
        // put the lower-case version back on every sync. Its sibling serverDisplayNameToRestore
        // was fixed first and this one was not, which left that bug live on the other half of the
        // contacts.
        if (!isAndroidsOwnDerivation(localFn, serverFn, rebuilt)) return

        SyncLog.d(TAG, "Not uploading a structured name Android derived for ${mapping.protonContactId}")
        vCard.structuredName = null
        // Put back the display name the card actually had, so a name the provider reassembled with
        // a space where the dot was does not overwrite the real one on Proton. As recorded, byte for byte (2.2.10): the
        // two are compared trimmed, and Kotlin's trim() takes a no-break space at a name's end, which restoring the
        // trimmed name would have taken off on Proton.
        val recorded = mapping.serverFn ?: return
        if (vCard.formattedName?.value != recorded) {
            SyncLog.d(TAG, "Restoring the display name Android rewrote for ${mapping.protonContactId}")
            vCard.setFormattedName(recorded)
        }
    }


    /**
     * Build a VCard from Android's ContactsContract for a given raw contact.
     * Reads all supported field types to prevent data loss on upload.
     */
    private fun buildVCardFromAndroid(
        provider: ContentProviderClient,
        rawContactId: Long,
        account: Account,
        /** The contact as read just before (PhoneCopyStore.read): which version wrote its rows, and where its name is. */
        phone: PhoneCopy,
        /** Groups an older version made that this sync left on the phone: no CATEGORIES ([resolveGroupTitle]). */
        staleGroupRows: Set<Long> = emptySet()
    ): VCard? {
        val vCard = VCard()

        val cursor = provider.query(
            ContactsContract.Data.CONTENT_URI,
            null,
            "${ContactsContract.Data.RAW_CONTACT_ID} = ?",
            arrayOf(rawContactId.toString()),
            null
        ) ?: return null
        phone.noRows = cursor.count == 0

        // What each row holds, and the TYPE its type becomes (since v1.4.27, so that home and work survive a round
        // trip), is PhoneFields' to say, as for the download. Proton's own TYPE and form go back up for a field the
        // phone left as the download made it (ProtonFieldForms.keep, 2.2.10: a typeless address went up as TYPE=other).
        val row = PhoneFields.Row { column -> cursor.getString(cursor.getColumnIndexOrThrow(column)) }
        try {
            while (cursor.moveToNext()) {
                val mimeType = cursor.getString(cursor.getColumnIndexOrThrow(ContactsContract.Data.MIMETYPE))
                when (mimeType) {
                    ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE -> {
                        // Prefer the full-resolution display photo over the auto-generated thumbnail.
                        // Photo.PHOTO is hard-capped at ~96x96 by Android's ContactsProvider; the
                        // un-scaled photo lives separately at DisplayPhoto.CONTENT_URI/<PHOTO_FILE_ID>.
                        // Reading PHOTO directly shrank a high-res phone photo to 96x96 after sync.
                        val photoFileIdCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Photo.PHOTO_FILE_ID)
                        val photoFileId = if (photoFileIdCol >= 0 && !cursor.isNull(photoFileIdCol)) cursor.getLong(photoFileIdCol) else 0L
                        var photoBytes: ByteArray? = null
                        if (photoFileId > 0) {
                            try {
                                val displayPhotoUri = ContentUris.withAppendedId(
                                    ContactsContract.DisplayPhoto.CONTENT_URI, photoFileId
                                )
                                provider.openAssetFile(displayPhotoUri, "r")?.use { afd ->
                                    afd.createInputStream().use { input ->
                                        photoBytes = input.readBytes()
                                    }
                                }
                                SyncLog.d(TAG, "Read display photo for raw contact $rawContactId: ${photoBytes?.size ?: 0} bytes (PHOTO_FILE_ID=$photoFileId)")
                            } catch (e: Exception) {
                                SyncLog.w(TAG, "Display photo read failed for $rawContactId, falling back to thumbnail: ${e.message}")
                            }
                        }
                        if (photoBytes == null || photoBytes!!.isEmpty()) {
                            // Fall back to the thumbnail blob — this happens when the contact only
                            // has a small photo to begin with (e.g. came from a sync that didn't
                            // populate display photo, or was set via an older API path).
                            photoBytes = cursor.getBlob(cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Photo.PHOTO))
                        }
                        if (photoBytes != null && photoBytes!!.isNotEmpty()) {
                            // Resize to MAX_CONTACT_PHOTO_SIZE max (see SyncConstants for rationale)
                            val resizedBytes = try {
                                val bmp = android.graphics.BitmapFactory.decodeByteArray(photoBytes, 0, photoBytes!!.size)
                                if (bmp != null && (bmp.width > SyncConstants.MAX_CONTACT_PHOTO_SIZE || bmp.height > SyncConstants.MAX_CONTACT_PHOTO_SIZE)) {
                                    val scale = SyncConstants.MAX_CONTACT_PHOTO_SIZE.toFloat() / maxOf(bmp.width, bmp.height)
                                    val scaled = android.graphics.Bitmap.createScaledBitmap(
                                        bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true
                                    )
                                    val out = java.io.ByteArrayOutputStream()
                                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
                                    if (scaled != bmp) scaled.recycle()
                                    bmp.recycle()
                                    out.toByteArray()
                                } else {
                                    bmp?.recycle()
                                    photoBytes!!
                                }
                            } catch (_: Exception) { photoBytes!! }
                            val photo = ezvcard.property.Photo(resizedBytes, ezvcard.parameter.ImageType.JPEG)
                            vCard.addPhoto(photo)
                        }
                    }
                    ContactsContract.CommonDataKinds.GroupMembership.CONTENT_ITEM_TYPE -> {
                        val groupRowId = cursor.getLong(cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.GroupMembership.GROUP_ROW_ID))
                        val groupTitle = resolveGroupTitle(provider, groupRowId, staleGroupRows)
                        if (groupTitle != null && groupTitle.lowercase() !in FORBIDDEN_GROUP_NAMES) {
                            val cat = vCard.categories
                            if (cat != null) {
                                cat.values.add(groupTitle)
                            } else {
                                vCard.categories = ezvcard.property.Categories().apply { values.add(groupTitle) }
                            }
                        }
                    }
                    else -> PhoneFields.addTo(vCard, mimeType, row, phone.current)
                }
            }
        } finally {
            cursor.close()
        }

        // Samsung-specific: profile_card portrait → second PHOTO with X-SAMSUNG-PORTRAIT=1.
        // Naturally scoped (only fires when the row exists, i.e. Samsung Contacts user
        // who actually set a portrait); other clients either ignore the second PHOTO or
        // see it as a duplicate avatar. That is an accepted trade-off.
        readSamsungPortraitForUpload(provider, rawContactId)?.let { portraitBytes ->
            val portraitPhoto = ezvcard.property.Photo(portraitBytes, ezvcard.parameter.ImageType.JPEG)
            portraitPhoto.parameters.put(ContactsMapper.PORTRAIT_PARAM_NAME, ContactsMapper.PORTRAIT_PARAM_VALUE)
            vCard.addPhoto(portraitPhoto)
            SyncLog.i(TAG, "Added Samsung portrait as second PHOTO for raw contact $rawContactId: ${portraitBytes.size} bytes")
        }

        // The Nickname name mode borrows the nickname row to hold the display name, and writes no
        // structured name at all so the provider has nothing to split. Before the fallback below, which
        // would reach past that row to the email address.
        PhoneFields.takeNameFromNickname(vCard, phone)

        // FN fallback: ensure FN is always present (Proton requires it)
        if (vCard.formattedName == null || vCard.formattedName.value.isNullOrBlank()) {
            val fn = when {
                vCard.structuredName != null -> {
                    listOfNotNull(vCard.structuredName.given, vCard.structuredName.family)
                        .filter { it.isNotBlank() }.joinToString(" ")
                }
                vCard.emails.isNotEmpty() -> vCard.emails.first().value
                else -> null
            }
            vCard.setFormattedName(if (fn.isNullOrBlank()) "Unknown" else fn)
        }

        // Enforce the name length limits of Proton's web client (WebClients
        // CONTACT_NAME_MAX_LENGTH and CONTACT_FIRST_LAST_NAME_MAX_LENGTH)
        val fnValue = vCard.formattedName?.value
        if (fnValue != null && fnValue.length > 190) {
            vCard.setFormattedName(fnValue.take(SyncConstants.MAX_CONTACT_FN_LENGTH))
        }
        val sn = vCard.structuredName
        if (sn != null) {
            if ((sn.given ?: "").length > SyncConstants.MAX_CONTACT_NAME_PART_LENGTH) sn.given = sn.given?.take(SyncConstants.MAX_CONTACT_NAME_PART_LENGTH)
            if ((sn.family ?: "").length > SyncConstants.MAX_CONTACT_NAME_PART_LENGTH) sn.family = sn.family?.take(SyncConstants.MAX_CONTACT_NAME_PART_LENGTH)
        }

        // Add PREF parameter to first email, phone, address
        if (vCard.emails.isNotEmpty()) {
            for ((i, email) in vCard.emails.withIndex()) {
                email.pref = i + 1
            }
        }
        if (vCard.telephoneNumbers.isNotEmpty()) {
            for ((i, tel) in vCard.telephoneNumbers.withIndex()) {
                tel.pref = i + 1
            }
        }
        if (vCard.addresses.isNotEmpty()) {
            for ((i, addr) in vCard.addresses.withIndex()) {
                addr.pref = i + 1
            }
        }

        // Return contact even if only has phone or notes (FN fallback ensures FN exists)
        return if (vCard.formattedName != null) {
            vCard
        } else {
            null
        }
    }

    /**
     * Read Samsung's portrait/profile-card photo for a raw contact, if one exists.
     *
     * Returns JPEG-encoded bytes resized to [SyncConstants.MAX_CONTACT_PHOTO_SIZE]
     * (matching the policy used for the primary photo), or null if the contact has
     * no `vnd.sec.cursor.item/profile_card` row.
     *
     * Strategy: prefer the full-resolution photo at the file ID stored in `data2`
     * (read via the standard `DisplayPhoto.CONTENT_URI` — Samsung uses Android's
     * shared photo asset store), fall back to the small `data15` BLOB if the file
     * ID lookup fails.
     */
    private fun readSamsungPortraitForUpload(
        provider: ContentProviderClient,
        rawContactId: Long
    ): ByteArray? {
        val cursor = provider.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data.DATA2, ContactsContract.Data.DATA15),
            "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(rawContactId.toString(), ContactsMapper.SAMSUNG_PROFILE_CARD_MIMETYPE),
            null
        ) ?: return null

        var rawBytes: ByteArray? = null
        try {
            if (!cursor.moveToFirst()) return null
            val portraitFileId = if (!cursor.isNull(0)) cursor.getLong(0) else 0L
            if (portraitFileId > 0) {
                try {
                    val displayPhotoUri = ContentUris.withAppendedId(
                        ContactsContract.DisplayPhoto.CONTENT_URI, portraitFileId
                    )
                    provider.openAssetFile(displayPhotoUri, "r")?.use { afd ->
                        afd.createInputStream().use { input ->
                            rawBytes = input.readBytes()
                        }
                    }
                    SyncLog.d(TAG, "Read Samsung portrait for raw contact $rawContactId: ${rawBytes?.size ?: 0} bytes (file ID=$portraitFileId)")
                } catch (e: Exception) {
                    SyncLog.w(TAG, "Samsung portrait file-ID read failed for $rawContactId: ${e.message}")
                }
            }
            if (rawBytes == null || rawBytes!!.isEmpty()) {
                rawBytes = cursor.getBlob(1)
            }
        } finally {
            cursor.close()
        }

        val bytes = rawBytes ?: return null
        if (bytes.isEmpty()) return null

        return try {
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bmp != null && (bmp.width > SyncConstants.MAX_CONTACT_PHOTO_SIZE || bmp.height > SyncConstants.MAX_CONTACT_PHOTO_SIZE)) {
                val scale = SyncConstants.MAX_CONTACT_PHOTO_SIZE.toFloat() / maxOf(bmp.width, bmp.height)
                val scaled = android.graphics.Bitmap.createScaledBitmap(
                    bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true
                )
                val out = java.io.ByteArrayOutputStream()
                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
                if (scaled != bmp) scaled.recycle()
                bmp.recycle()
                out.toByteArray()
            } else {
                bmp?.recycle()
                bytes
            }
        } catch (_: Exception) { bytes }
    }

    /**
     * Extract base64-encoded photo data from data URI PHOTO lines in a vCard string.
     * Handles Proton's escaped comma format: PHOTO;PREF=1:data:image/jpeg;base64\,/9j/...
     */
    private fun extractDataUriPhotos(vCardString: String, propertyName: String): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        val lines = vCardString.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val upperLine = line.uppercase()
            if (upperLine.startsWith("$propertyName;") || upperLine.startsWith("$propertyName:")) {
                // Collect continuation lines (folded lines start with space/tab)
                val fullLine = StringBuilder(line)
                while (i + 1 < lines.size && lines[i + 1].startsWith(" ")) {
                    i++
                    fullLine.append(lines[i].substring(1)) // remove leading space
                }
                val fullValue = fullLine.toString()

                // Find base64 data after "base64\," or "base64,"
                val base64Marker = "base64"
                val markerIdx = fullValue.indexOf(base64Marker, ignoreCase = true)
                if (markerIdx >= 0) {
                    var dataStart = markerIdx + base64Marker.length
                    // Skip past \, or , delimiter
                    while (dataStart < fullValue.length && (fullValue[dataStart] == '\\' || fullValue[dataStart] == ',')) {
                        dataStart++
                    }
                    val base64Data = fullValue.substring(dataStart).trim()
                    if (base64Data.isNotEmpty()) {
                        try {
                            val decoded = android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
                            result.add(decoded)
                        } catch (e: Exception) {
                            SyncLog.w(TAG, "Failed to decode $propertyName base64: ${e.message}")
                        }
                    }
                }
            }
            i++
        }
        return result
    }

    /**
     * Remove all lines for a given property (including folded continuation lines).
     */
    private fun removePropertyLines(vCardString: String, propertyName: String): String {
        val result = StringBuilder()
        val lines = vCardString.lines()
        var i = 0
        var skipping = false
        while (i < lines.size) {
            val line = lines[i]
            val upperLine = line.uppercase()
            if (upperLine.startsWith("$propertyName;") || upperLine.startsWith("$propertyName:")) {
                skipping = true
            } else if (skipping && line.startsWith(" ")) {
                // continuation line of skipped property
            } else {
                skipping = false
                result.appendLine(line)
            }
            i++
        }
        return result.toString().trimEnd()
    }


    /**
     * Put locally-held contacts back in the upload phase's path after a rules change.
     *
     * These were created on the phone and held back by an upload rule, so they carry no mapping and
     * no dirty flag. Nothing would otherwise reconsider them, and a rule the user relaxed would
     * never take effect for them.
     *
     * Returns the ids it actually marked, which is narrower than the input when the provider refuses
     * an update. A caller that RELEASES protection must release only these: a row that could not be
     * marked is still unmapped and still clean, which is the shape the orphan sweep hard-deletes.
     */
    private fun markKeptLocalDirty(
        account: Account,
        provider: ContentProviderClient,
        rawContactIds: Set<Long>,
        why: String = "Rules changed"
    ): Set<Long> {
        if (rawContactIds.isEmpty()) return emptySet()
        val marked = mutableSetOf<Long>()
        val values = ContentValues().apply { put(ContactsContract.RawContacts.DIRTY, 1) }
        var updated = 0
        for (id in rawContactIds) {
            try {
                val rows = provider.update(
                    SyncUtils.asCallerSyncAdapter(
                        ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, id),
                        account
                    ),
                    values, null, null
                )
                updated += rows
                if (rows > 0) marked.add(id)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not re-open locally-held contact $id: ${e.message}")
            }
        }
        SyncLog.i(TAG, "$why: re-opened $updated contact(s) for the upload")
        return marked
    }

    /**
     * Proton label ids resolved two ways, plus whether the fetch actually worked.
     *
     * [names] exists because contact filter rules are written against group *names* while the
     * contact header carries only ids. [fetched] matters more: this function swallows its own
     * exceptions and returns empty maps on failure, which downstream reads as "this contact is in
     * no groups". A filter must be able to tell that apart from a genuinely ungrouped contact, or
     * one failed request could propose an entire address book for removal, and since 2.2.10 a download
     * keeps a contact's phone groups while it is false (ContactGroupLinks.membershipWrite).
     *
     * [groupless]: labels that have no phone group by design (a system label's name, or one whose group the phone
     * deleted while its deletion has not reached Proton); [gone], [legacyStale] and [legacyTombstones]: groups to take
     * off the phone once the contact listing confirms it ([removeGroupsGoneFromProton], B-111).
     */
    private data class ContactLabels(
        val groupRowIds: Map<String, Long>,
        val names: Map<String, String>,
        val fetched: Boolean,
        val groupless: Set<String> = emptySet(),
        val gone: List<ContactGroupLinks.Gone> = emptyList(),
        val legacyStale: List<Long> = emptyList(),
        val legacyTombstones: List<ContactGroupLinks.LegacyTombstone> = emptyList(),
        /** Filled by [removeGroupsGoneFromProton]: the groups of [legacyStale] still on the phone, left out of uploads. */
        val staleGroupRows: MutableSet<Long> = HashSet(),
        /** The phone's groups as this sync read them, before it sent or wrote any (ContactsRunNotes.leavesGroupChange). */
        val phoneGroups: List<ContactGroupLinks.PhoneGroup>? = null,
    ) {
        /** The group names only as a count (2.2.10, B-117): the user chose them. */
        override fun toString(): String =
            "ContactLabels(groupRowIds=$groupRowIds, names=${names.size}, fetched=$fetched, groupless=$groupless, " +
                "gone=$gone, legacyStale=$legacyStale, legacyTombstones=$legacyTombstones, staleGroupRows=$staleGroupRows)"
    }

    /**
     * Fetch Proton's contact groups and bring the phone's groups in step with them (ContactGroupLinks, B-111, 2.2.10):
     * link each group to its label by id (Groups.SOURCE_ID), a group of an older version by its exact name; send a group
     * deleted or renamed on the phone to Proton, or, while a Remote-to-Local full re-sync is open and the group is still as
     * its preparation saw it, take Proton's instead (FullResyncContacts.groupsTakingProtons, B-092); take a name changed in
     * Proton web; make a group for each new label. Through 2.2.9 groups were found by name only, so a group deleted in
     * Proton web stayed on the phone, and a deletion on the phone also deleted a label
     * of the same name made in Proton web later. A group deleted on the phone under an older version (no link) is never
     * sent (ContactGroupLinks.LegacyTombstone). Groups whose label is gone, and those an older version left, are removed
     * after the contact listing, by [removeGroupsGoneFromProton]. Nothing of it when the labels or the phone's groups
     * cannot be read: the download then keeps every contact's phone groups. Logs ids, never group names.
     */
    private suspend fun syncContactLabels(
        accountName: String,
        account: Account,
        provider: ContentProviderClient
    ): ContactLabels {
        val unread = ContactLabels(emptyMap(), emptyMap(), fetched = false, phoneGroups = ContactGroupRows.read(provider, account))
        val labels = try {
            val response = apiClient.getContactLabels(accountName)
            if (!response.isSuccessful) {
                SyncLog.w(TAG, "Failed to fetch contact labels: HTTP ${response.code()}${response.protonErrorSuffix()}")
                return unread
            }
            response.body()?.labels ?: return unread
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "Error fetching contact labels: ${e.javaClass.simpleName}")
            return unread
        }
        SyncLog.d(TAG, "Fetched ${labels.size} contact labels")
        val groups = ContactGroupRows.read(provider, account) ?: run {
            SyncLog.w(TAG, "Could not read the phone's contact groups; groups are left as they are this sync")
            return unread
        }
        // The groups an open Remote-to-Local full re-sync brings back as Proton has them: those still as its preparation
        // saw them (B-092, 2.2.10), never a deletion or rename made after the press.
        val takesProtons = FullResyncContacts.groupsTakingProtons(
            groups, FullResyncRuns.open(context, accountName, FullResyncRecord.TYPE_CONTACTS, TAG)
        )
        val plan = ContactGroupLinks.plan(
            labels.map { ContactGroupLinks.Label(it.id, it.name, it.color) }, groups
        ) { it.rowId in takesProtons }
        val names = labels.associateTo(HashMap()) { it.id to it.name }
        val links = HashMap(plan.links)
        val groupless = labels.filterNot { ContactGroupLinks.usableName(it.name) }.mapTo(HashSet()) { it.id }
        sendGroupDeletions(accountName, account, provider, plan.protonDeletes, names, groupless)
        sendGroupRenames(accountName, account, provider, plan.renames, names)
        applyGroupPlan(account, provider, plan, links)
        return ContactLabels(links, names, fetched = true, groupless, plan.gone, plan.legacyStale, plan.legacyTombstones, phoneGroups = groups)
    }

    /**
     * Groups deleted on the phone whose label is still on Proton ([deletes], linked ones only: one an older version left
     * is never sent, ContactGroupLinks.LegacyTombstone): the label is deleted on Proton, as a deletion on the phone did
     * through 2.2.9, now by its id, then the phone's tombstone goes. A label already gone
     * (HTTP 404, or Code 2501) counts as deleted. One Proton refuses or that the connection did not carry keeps its
     * tombstone and is sent again by the next sync; meanwhile its label has no phone group ([groupless]). [names] loses
     * each deleted label. Logs the Code only: Proton's Error can quote the group's name.
     */
    private suspend fun sendGroupDeletions(
        accountName: String,
        account: Account,
        provider: ContentProviderClient,
        deletes: List<ContactGroupLinks.ProtonDelete>,
        names: MutableMap<String, String>,
        groupless: MutableSet<String>
    ) {
        for (d in deletes) {
            groupless += d.labelId
            val answer = try {
                apiClient.deleteContactLabel(accountName, d.labelId).let { r ->
                    if (r.isSuccessful) 200 to null
                    else r.code() to me.proton.sync.api.ProtonApiError.parse(r.errorBody()?.string())?.first
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not send the deletion of contact group ${d.labelId} to Proton (${e.javaClass.simpleName}); tried again next sync")
                continue
            }
            if (answer.first != 200 && answer.first != 404 && answer.second != 2501) {
                SyncLog.w(
                    TAG,
                    "Proton did not delete contact group ${d.labelId}: HTTP ${answer.first}" +
                        me.proton.sync.api.ProtonApiError.format(answer.second, null) + "; tried again next sync"
                )
                continue
            }
            names.remove(d.labelId)
            SyncLog.i(TAG, "Deleted contact group ${d.labelId} on Proton: it was deleted on this phone")
            try {
                ContactGroupRows.purge(provider, account, d.rowId)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not remove the deleted group row ${d.rowId} (${e.javaClass.simpleName}); the next sync removes it")
            }
        }
    }

    /**
     * Groups renamed on the phone ([renames]): the new name goes to Proton with the label's own colour (a PUT without it
     * recolours the group), as Proton web's group editor sends it. One Proton refuses (a name another group has, say)
     * takes Proton's name back on the phone; one the connection did not carry, or that Proton answers with a passing
     * status (a human verification included since 2.2.10, ContactUploadRefusals.isTransient), is sent again by the next
     * sync, and meanwhile uploads name the group as Proton has it (ContactGroupLinks.categoryName).
     */
    private suspend fun sendGroupRenames(
        accountName: String,
        account: Account,
        provider: ContentProviderClient,
        renames: List<ContactGroupLinks.PushRename>,
        names: MutableMap<String, String>
    ) {
        for (r in renames) {
            // A label without a colour (Proton always gives one) cannot be renamed without recolouring it: Proton's name.
            val color = r.label.color
            // The answer's status, and its Code where it failed: a human verification (422 with Code 9001) is the session's,
            // not a refusal of the name (2.2.10). Taken for one through 2.2.9, it put Proton's name back on the phone, and
            // the user's rename was lost.
            val answer = if (color == null) 0 to null else try {
                apiClient.updateContactLabel(accountName, r.label.id, UpdateLabelRequest(name = r.newName, color = color))
                    .let { if (it.isSuccessful) 200 to null else it.code() to me.proton.sync.api.protonErrorCode(it.errorBody()?.string()) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not send the new name of contact group ${r.label.id} to Proton (${e.javaClass.simpleName}); tried again next sync")
                continue
            }
            val code = answer.first
            val sent = code == 200
            if (!sent && ContactUploadRefusals.isTransient(code, answer.second)) {
                SyncLog.w(TAG, "Could not rename contact group ${r.label.id} on Proton: HTTP $code; tried again next sync")
                continue
            }
            val name = if (sent) r.newName else r.label.name
            if (sent) names[r.label.id] = r.newName
            val record = ContactGroupLinks.Record(r.rowId, r.label.id, name, retitle = !sent, expectTitle = r.newName)
            val kept = try {
                ContactGroupRows.record(provider, account, record)
            } catch (e: Exception) {
                false
            }
            SyncLog.i(
                TAG,
                if (sent) "Renamed contact group ${r.label.id} on Proton: it was renamed on this phone"
                else "Proton refused the new name of contact group ${r.label.id} (" +
                    (if (code == 0) "no colour to send with it" else "HTTP $code") + "); " +
                    if (kept) "its name on Proton is back on this phone" else "tried again next sync"
            )
        }
    }

    /**
     * The phone's side of [plan]: links recorded and names Proton changed taken ([ContactGroupLinks.Plan.records]),
     * tombstones with nothing left to send removed, and a group made for each label without one, added to [links]. A
     * row a write misses (changed meanwhile, or a provider error) is left for the next sync.
     */
    private fun applyGroupPlan(
        account: Account,
        provider: ContentProviderClient,
        plan: ContactGroupLinks.Plan,
        links: MutableMap<String, Long>
    ) {
        var recorded = 0
        var retitled = 0
        for (r in plan.records) {
            val ok = try {
                ContactGroupRows.record(provider, account, r)
            } catch (e: Exception) {
                false
            }
            if (ok) recorded++
            if (ok && r.retitle) retitled++
        }
        var purged = 0
        for (rowId in plan.purge) {
            purged += try {
                ContactGroupRows.purge(provider, account, rowId)
            } catch (e: Exception) {
                0
            }
        }
        var created = 0
        for (label in plan.create) {
            val rowId = try {
                ContactGroupRows.create(provider, account, label)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not make a phone group for contact group ${label.id} (${e.javaClass.simpleName}); its contacts keep their groups")
                null
            } ?: continue
            links[label.id] = rowId
            created++
        }
        if (recorded + purged + created > 0) {
            SyncLog.i(
                TAG,
                "Contact groups of ${account.name}: $recorded linked or brought in step (of which $retitled took Proton's " +
                    "name), $created made, $purged deleted group row(s) removed"
            )
        }
    }

    /**
     * Take off the phone the groups whose label Proton no longer has, and the groups an older version left (B-111,
     * 2.2.10): a linked group once no contact of [allContacts] lists its label any more; a group an older version made
     * whose name no label has (one Proton web deleted or renamed before 2.2.10); and a group deleted on the phone under an
     * older version (a tombstone, never sent to Proton: ContactGroupLinks.LegacyTombstone). None while Proton lists no
     * contact at all and the phone has synced ones, the shape RemoteDeletionGuard holds for the user's answer. As the
     * sync adapter, so Android removes the group and its memberships for good.
     *
     * Before a group an older version left goes, its contacts are brought into the groups Proton has for them: a group
     * Proton web renamed before 2.2.10 kept them in the group of the old name, 2.2.9 wrote downloads into a tombstone of
     * the label's name (findOrCreateGroup matched it), and a group deleted on the phone whose label stayed on Proton took
     * its memberships along. One holding an unsent edit gets them added on the phone ([carryEdits]), so its upload
     * carries them; the others are fetched again, in this run and until a download writes every group of theirs
     * (ContactGroupLinks.STALE_GROUPS). The groups an older version made that stay on the phone this sync go into
     * [ContactLabels.staleGroupRows]: the uploads leave them out ([resolveGroupTitle]). Logs ids only.
     */
    private suspend fun removeGroupsGoneFromProton(
        account: Account,
        parentAccountName: String,
        provider: ContentProviderClient,
        labels: ContactLabels,
        allContacts: List<ContactMeta>
    ) {
        if (!labels.fetched || (labels.gone.isEmpty() && labels.legacyStale.isEmpty() && labels.legacyTombstones.isEmpty())) return
        val listed = allContacts.flatMapTo(HashSet()) { it.labelIds.orEmpty() }
        val mappings = contactSyncDao.getAllByAccount(parentAccountName)
        val looksEmpty = allContacts.isEmpty() && mappings.any { it.androidRawContactId != null }
        // Each contact on the phone that Proton lists, by its raw contact.
        val headers = allContacts.associateBy { it.id }
        val onPhone = HashMap<Long, ContactMeta>()
        for (m in mappings) {
            val raw = m.androidRawContactId ?: continue
            onPhone[raw] = headers[m.protonContactId] ?: continue
        }
        val outcome = removalPlan(
            account, provider, labels, listed, looksEmpty, labelsAgree = labels.names.keys.containsAll(listed),
            labelsOf = onPhone.mapValues { it.value.labelIds }
        )
        var refetch = 0
        for (raw in outcome.refetch) {
            val id = onPhone[raw]?.id ?: continue
            if (contactSyncDao.setServerLabels(parentAccountName, id, ContactGroupLinks.STALE_GROUPS) > 0) refetch++
        }
        if (outcome.removed + outcome.purged + outcome.carried + refetch > 0) {
            SyncLog.i(
                TAG,
                "Removed ${outcome.removed} contact group(s) Proton no longer has and ${outcome.purged} group(s) an older " +
                    "version deleted on the phone; ${outcome.carried} contact(s) with an unsent edit given their Proton " +
                    "groups, $refetch fetched again"
            )
        }
        labels.staleGroupRows += outcome.stillThere
    }

    /** What [removalPlan] did. [stillThere]: the groups an older version made that stay on the phone this sync. */
    private class GroupRemoval {
        var removed = 0
        var purged = 0
        var carried = 0
        var held = 0
        val refetch = HashSet<Long>()
        val stillThere = HashSet<Long>()
    }

    /**
     * [removeGroupsGoneFromProton]'s provider part. [labelsAgree]: every group the listing names is among the labels this
     * sync read, without which no group an older version left goes, being known by its name only: a label read that came
     * back short would otherwise take groups whose contacts are still in them. [labelsOf]: Proton's groups of each
     * contact on the phone, by raw contact. Not suspend, for the ART limits.
     */
    private fun removalPlan(
        account: Account,
        provider: ContentProviderClient,
        labels: ContactLabels,
        listed: Set<String>,
        looksEmpty: Boolean,
        labelsAgree: Boolean,
        labelsOf: Map<Long, List<String>?>
    ): GroupRemoval {
        val out = GroupRemoval()
        for (g in labels.gone) {
            if (!ContactGroupLinks.removableGone(g.labelId, listed, looksEmpty)) {
                out.held++
                continue
            }
            out.removed += try {
                ContactGroupRows.removeLinked(provider, account, g.rowId, g.labelId)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not remove group row ${g.rowId} of contact group ${g.labelId} (${e.javaClass.simpleName}); tried again next sync")
                0
            }
        }
        // The groups an older version left go only where removableLegacy allows it; until then none of their contacts is
        // touched (null: held this sync).
        val edited = ContactGroupRows.editedRows(provider, account)
            ?.takeIf { ContactGroupLinks.removableLegacy(looksEmpty, labelsAgree, editsCarried = true) }
        for (rowId in labels.legacyStale) removeLegacyGroup(account, provider, rowId, edited, labels.groupRowIds, labelsOf, out)
        for (t in labels.legacyTombstones) purgeLegacyTombstone(account, provider, t, edited, labels.groupRowIds, labelsOf, out)
        if (out.held > 0) {
            SyncLog.i(TAG, "Kept ${out.held} contact group(s) whose label is not listed, or that an older version left, until Proton's contacts confirm it")
        }
        return out
    }

    /**
     * A group an older version made whose name no label has ([removalPlan]): its members with an unsent edit get their
     * Proton groups ([carryEdits]), then it goes and the others are fetched again. It stays this sync ([edited] null, a
     * provider read or write failed) with every member as it is, and the uploads leave it out.
     */
    private fun removeLegacyGroup(
        account: Account,
        provider: ContentProviderClient,
        rowId: Long,
        edited: Set<Long>?,
        links: Map<String, Long>,
        labelsOf: Map<Long, List<String>?>,
        out: GroupRemoval
    ) {
        val inGroup = ContactGroupRows.members(provider, account, rowId)
        val carried = if (inGroup != null && edited != null) carryEdits(account, provider, inGroup, edited, links, labelsOf, null) else null
        if (inGroup == null || edited == null || carried == null) {
            out.held++
            out.stillThere += rowId
            return
        }
        val gone = try {
            ContactGroupRows.removeLegacy(provider, account, rowId)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not remove group row $rowId (${e.javaClass.simpleName}); tried again next sync")
            0
        }
        out.carried += carried
        if (gone > 0) {
            out.removed += gone
            out.refetch += inGroup - edited
        } else {
            out.stillThere += rowId
        }
    }

    /**
     * A group deleted on the phone under an older version (ContactGroupLinks.LegacyTombstone, [removalPlan]), whose
     * deletion is never sent: its members, which 2.2.9 wrote there, and the contacts Proton lists under the label of its
     * name that are not in that label's group (ContactGroupLinks.strays: the deletion took their memberships along) get
     * their Proton groups, by [carryEdits] where they hold an unsent edit and by a new fetch otherwise. Then the row goes.
     * It stays this sync ([edited] null, a provider read or write failed) with every contact as it is.
     */
    private fun purgeLegacyTombstone(
        account: Account,
        provider: ContentProviderClient,
        t: ContactGroupLinks.LegacyTombstone,
        edited: Set<Long>?,
        links: Map<String, Long>,
        labelsOf: Map<Long, List<String>?>,
        out: GroupRemoval
    ) {
        val inGroup = ContactGroupRows.members(provider, account, t.rowId)
        val labelGroup = t.labelId?.let { links[it] }
        val inLabelGroup = if (labelGroup == null) emptySet() else ContactGroupRows.members(provider, account, labelGroup)
        if (inGroup == null || inLabelGroup == null || edited == null) {
            out.held++
            return
        }
        val strays = t.labelId?.let { ContactGroupLinks.strays(it, labelsOf, inLabelGroup) }.orEmpty() - inGroup
        val carried = carryEdits(account, provider, inGroup, edited, links, labelsOf, null)
            ?.let { n -> carryEdits(account, provider, strays, edited, links, labelsOf, t.labelId)?.plus(n) }
        if (carried == null) {
            out.held++
            return
        }
        out.purged += try {
            ContactGroupRows.purge(provider, account, t.rowId)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not remove the deleted group row ${t.rowId} (${e.javaClass.simpleName}); the next sync removes it")
            0
        }
        out.carried += carried
        // Fetched again whether or not the row went: a download rewrites their memberships, that row's among them.
        out.refetch += (inGroup + strays) - edited
    }

    /**
     * Give each of [rows] that holds an unsent edit ([edited]) the phone groups of its Proton groups ([labelsOf]; of
     * [only] alone, when given) it is not in (ContactGroupLinks.groupsToAdd), before a group an older version left goes:
     * its upload then carries them, where it would have taken them off Proton. Returns how many got any, or null when the
     * provider failed, which keeps that group this sync.
     */
    private fun carryEdits(
        account: Account,
        provider: ContentProviderClient,
        rows: Set<Long>,
        edited: Set<Long>,
        links: Map<String, Long>,
        labelsOf: Map<Long, List<String>?>,
        only: String?
    ): Int? {
        var carried = 0
        for (raw in rows) {
            val labelIds = labelsOf[raw]
            if (raw !in edited || labelIds.isNullOrEmpty()) continue
            val memberOf = ContactGroupRows.groupsOf(provider, account, raw) ?: return null
            val add = ContactGroupLinks.groupsToAdd(labelIds, links, memberOf, only)
            if (add.isEmpty()) continue
            if (!ContactGroupRows.addMemberships(provider, account, raw, add)) return null
            carried++
        }
        return carried
    }

    /**
     * What an upload puts into CATEGORIES for group row [groupRowId] (ContactGroupRows.categoryName): a group deleted on
     * the phone (DELETED=1, kept until synced) uploads none, so a membership left in it does not bring the group back to
     * Proton (B-110 review); a linked group whose new name has not reached Proton yet is named as Proton has it (B-111);
     * and a group an older version made that this sync left on the phone ([staleGroupRows]: its name no label has, and
     * it could not go yet) uploads none either. Named, it made a label of that old name again on Proton, which undid a
     * deletion in Proton web or split a renamed group in two, and the upload linked the group to it for good (B-111
     * review, 2.2.10).
     */
    private fun resolveGroupTitle(provider: ContentProviderClient, groupRowId: Long, staleGroupRows: Set<Long>): String? =
        if (groupRowId in staleGroupRows) null else ContactGroupRows.categoryName(provider, groupRowId)

    private suspend fun fetchAllContacts(accountName: String): List<ContactMeta>? {
        val allContacts = mutableListOf<ContactMeta>()
        var page = 0

        while (true) {
            val response = apiClient.getContacts(accountName, page = page, pageSize = PAGE_SIZE)
            if (!response.isSuccessful) {
                val code = response.code()
                val errorBody = try { response.errorBody()?.string() } catch (_: Exception) { null }
                val protonCode = ProtonApiError.parse(errorBody)?.first
                SyncLog.e(TAG, "Failed to fetch contacts page $page: HTTP $code${ProtonApiError.describe(errorBody)}")
                // A 403 with a Code of its own (ProtonRefusal: a refused app version, a human verification) is not the session's.
                if (code == 401 || code == 403 && ProtonRefusal.of(code, protonCode) == ProtonRefusal.REQUEST) {
                    throw Exception("Auth failed fetching contacts: HTTP $code")
                }
                // The status as the run's reason (B-019), ahead of the caller's general one (the first recorded wins).
                SyncUtils.recordSwallowedFailure("contacts", accountName, "Failed to fetch contacts from server: " + ProtonRefusal.reason(code, protonCode))
                return null
            }

            val body = response.body() ?: return null
            allContacts.addAll(body.contacts)

            if (body.contacts.size < PAGE_SIZE) break
            page++
        }

        return allContacts
    }

    private suspend fun fetchContactDetail(accountName: String, contactId: String): me.proton.sync.api.models.ContactDetail? {
        val response = apiClient.getContact(accountName, contactId)
        if (!response.isSuccessful) noteNotFetched(contactId, response) else runNotes?.readAfterAll(contactId)
        return response.body()?.contact
    }

    /**
     * Proton's failed answer [response] to the download's read of contact [contactId]. One about the connection or the session
     * (ContactUploadRefusals.isTransient) says nothing about the contact, and fails the run, but for a server error the
     * contact goes on getting ([settleUnreadContacts]). Any other is only logged: a contact not found was deleted on Proton since the list was read, and one Proton refuses to give would
     * fail every sync for good. Non-suspend.
     */
    private fun noteNotFetched(contactId: String, response: retrofit2.Response<*>) {
        val code = response.code()
        val error = ProtonApiError.parse(try { response.errorBody()?.string() } catch (_: Exception) { null })
        SyncLog.e(TAG, "Failed to fetch contact detail $contactId: HTTP $code${ProtonApiError.format(error?.first, error?.second)}")
        if (ContactUploadRefusals.isTransient(code, error?.first)) {
            runNotes?.notRead(contactId, code)
        }
    }

    /**
     * Once the contacts [toFetch] are read: those Proton gave no answer about (ContactsRunNotes.notRead) fail the run with the
     * wording of the contact list's own read ([reportDownloadFailure]; no text for a 401, which the session's own handling
     * answers), except those given up on (ContactReadFailures, 2.2.12), which the lasting notice names. That is posted, brought
     * up to date and withdrawn as the refused deletions' one. Names appear in the notification only. Non-suspend.
     */
    private fun settleUnreadContacts(parentAccountName: String, toFetch: List<ContactMeta>, existingMappings: Map<String, ContactSyncEntity>) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val outcome = ContactReadFailures.settle(
            ContactReadFailures.counts(prefs, parentAccountName), runNotes?.unread().orEmpty(),
            ContactReadFailures.Asked(toFetch.size, runNotes?.listedCount ?: 0), System.currentTimeMillis()
        )
        ContactReadFailures.store(prefs, parentAccountName, outcome.counts)
        outcome.failsWith?.let { code -> runNotes?.downloadFailed(if (code == 401) null else "Failed to fetch contacts from server: HTTP $code") }
        val now = ContactReadFailures.givenUp(outcome.counts)
        if (now.isNotEmpty()) SyncLog.w(TAG, "Proton cannot give ${now.size} contact(s) of $parentAccountName, asked for again at every sync; they fail none any more")
        val notice = ContactDeletionFailures.noticeOf(ContactReadFailures.noticedIds(prefs, parentAccountName), now) {
            SyncNotificationHelper.isContactsUnreadShown(context, parentAccountName)
        }
        if (notice == ContactDeletionFailures.Notice.CANCEL) {
            SyncNotificationHelper.cancelContactsUnread(context, parentAccountName)
        } else if (notice == ContactDeletionFailures.Notice.POST) {
            SyncNotificationHelper.notifyContactsUnread(
                context, parentAccountName,
                toFetch.filter { it.id in now }.map { it.name to ContactReadFailures.OnPhone.of(existingMappings[it.id], it.modifyTime) }.sortedBy { it.second }
            )
        }
        ContactReadFailures.rememberNoticed(prefs, parentAccountName, now)
    }

    private fun showConflictNotification(
        contactMeta: ContactMeta,
        accountName: String,
        rawContactId: Long,
        provider: ContentProviderClient
    ) {
        // Never for an account that is gone (2.2.10, SH-1): removed while this sync ran, after the accounts listener took
        // its prompts down, a prompt posted now would stay up and be answered for an account signed in again under that
        // name (ContactConflictPrompts).
        if (!ContactConflictPrompts.accountExists(context, accountName)) {
            SyncLog.i(TAG, "Conflict notification for contact ${contactMeta.id} not shown: its account no longer exists")
            return
        }
        // Get contact display name from Android
        val contactName = try {
            val cursor = provider.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME),
                "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                arrayOf(rawContactId.toString(), ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE),
                null
            )
            cursor?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) { null }
            ?: context.getString(me.proton.sync.R.string.notification_contact_conflict_unnamed)

        val notificationId = ContactConflictPrompts.idOf(contactMeta.id)
        // Under a tag naming the account (2.2.10, SH-1), so that its removal and a rename can take the prompt down
        // (ContactConflictPrompts); the buttons carry the tag to take it down themselves.
        val notificationTag = ContactConflictPrompts.tagOf(accountName)
        val phoneCopy = phoneCopyOf(accountName, provider, rawContactId)

        fun makeActionIntent(action: String): PendingIntent {
            val intent = Intent(context, ConflictResolutionReceiver::class.java).apply {
                putExtra(ConflictResolutionReceiver.EXTRA_CONTACT_ID, contactMeta.id)
                putExtra(ConflictResolutionReceiver.EXTRA_ACCOUNT_NAME, accountName)
                putExtra(ConflictResolutionReceiver.EXTRA_ACTION, action)
                putExtra(ConflictResolutionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                putExtra(ConflictResolutionReceiver.EXTRA_NOTIFICATION_TAG, notificationTag)
                // The version of Proton's this prompt asks about: "Keep mine" stands for that one (2.2.10).
                putExtra(ConflictResolutionReceiver.EXTRA_MODIFY_TIME, contactMeta.modifyTime)
                // And the phone's version: "Use Proton's" drops that one, not an edit made since (2.2.10).
                putExtra(ConflictResolutionReceiver.EXTRA_PHONE_COPY, phoneCopy)
                // Unique action string to prevent PendingIntent reuse
                this.action = "me.proton.sync.CONFLICT_${action}_${contactMeta.id}"
            }
            return PendingIntent.getBroadcast(
                context, notificationId + action.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        // Translated, and worded like the calendar's conflict prompt (SyncNotificationHelper), whose two action
        // labels it reuses: both ask the same question about the same kind of choice. These were hardcoded
        // English ("Use local" / "Use remote") before, so every non-English phone saw them untranslated.
        val body = context.getString(me.proton.sync.R.string.notification_contact_conflict_body, contactName)
        val notification = NotificationCompat.Builder(context, ProtonSyncApp.CHANNEL_CONFLICT)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(context.getString(me.proton.sync.R.string.notification_contact_conflict_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(false)
            .setOngoing(true)
            // Every sync posts it again while the collision stands: only one no longer on screen alerts anew (2.2.10).
            .setOnlyAlertOnce(true)
            .addAction(
                0, context.getString(me.proton.sync.R.string.notification_conflict_keep_remote),
                makeActionIntent(ConflictResolutionReceiver.ACTION_USE_REMOTE)
            )
            .addAction(
                0, context.getString(me.proton.sync.R.string.notification_conflict_keep_local),
                makeActionIntent(ConflictResolutionReceiver.ACTION_USE_LOCAL)
            )
            .addAction(
                0, context.getString(me.proton.sync.R.string.btn_skip),
                makeActionIntent(ConflictResolutionReceiver.ACTION_SKIP)
            )
            .build()

        try {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm?.notify(notificationTag, notificationId, notification)
        } catch (e: SecurityException) {
            SyncLog.w(TAG, "Cannot post conflict notification: ${e.message}")
        }

        SyncLog.i(TAG, "Conflict notification shown for contact ${contactMeta.id}")
    }

}
