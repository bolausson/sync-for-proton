package me.proton.sync.contacts

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Im
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import androidx.preference.PreferenceManager
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.contacts.filter.ContactFilterStore
import me.proton.sync.contacts.filter.FilterRuleSet
import me.proton.sync.contacts.filter.RuleAction
import me.proton.sync.contacts.filter.RuleDirection
import java.io.IOException

/**
 * The first contacts syncs after the user started over (recovery.StartOver, 2.2.10): the sync database is empty, and the
 * phone's contacts, unlike its events, carry no Proton id. So everything comes down as new contacts, and the sync's orphan
 * sweep (ContactsSyncAdapter.sweepOrphanedLocalContacts) then removes the old copies: clean contacts without a mapping.
 *
 * Some of those are no old copy: a contact deleted on Proton that the user keeps on this phone ("Keep on phone"), one the
 * open question about a large deletion was about, one a contact filter was asked about, and every contact when Proton's
 * list came down short. They would go without a question, and the phone has the only copy. So while the start-over's mark
 * is there (SyncPreferences.startOverContactsKey), a contact goes only once its copy from Proton is on the phone
 * ([copies]), and takes along what only the phone knows of it: the rows no sync sends or writes ([toCarry]), what no
 * upload up to 2.2.9 sent of the others ([UnsentDetails], R13-CON-1), its place in the groups made here that Proton does not
 * have, and what Android keeps with it ([carryOver]). Where one of the user's rules can keep an edit from Proton
 * ([holdsEdits]), which leaves the contact clean and is written down nowhere, it stays too while it says anything its copy
 * then does not ([copySaysAll]). The others stay, unsynced. The mark goes with the last of them. Where nothing is certain
 * (the phone's contacts cannot be read), all stay for the next sync.
 */
internal object StartOverContacts {

    private const val TAG = "ContactsSync"
    private val BETWEEN_WORDS = Regex("[^\\p{L}\\p{N}]+")

    /**
     * What a contact is told by: its [name] as words, whatever their order, and its phone [numbers] and email
     * [addresses]. Not the rest (a note, a postal address, a birthday), which an older version of the app may have written
     * in another form: every contact would then stay beside its new copy.
     */
    data class Content(val name: Set<String>, val numbers: Set<String>, val addresses: Set<String>) {
        val isEmpty: Boolean get() = name.isEmpty() && numbers.isEmpty() && addresses.isEmpty()
        val reachable: Boolean get() = numbers.isNotEmpty() || addresses.isNotEmpty()

        /**
         * The letters and digits of its name, in their order, without the borders between its words: a name the merge up to
         * 2.2.9 cut where web folded it right after a space ("...Stations xxxxNorth Office") has the same (R13-CON-4).
         */
        val letters: String get() = name.joinToString("")

        /** Whether [copy] has everything this contact is told by. One that is only a name is no part of one that can be called. */
        fun isIn(copy: Content): Boolean = !isEmpty && name == copy.name && reaches(copy)

        /** Whether [copy] has every number and address of this contact, and either both can be called or neither. */
        fun reaches(copy: Content): Boolean =
            reachable == copy.reachable && copy.numbers.containsAll(numbers) && copy.addresses.containsAll(addresses)

        /** Counts only: what the user wrote is not for a log (B-117). */
        override fun toString(): String = "Content(name=${name.size}, numbers=${numbers.size}, addresses=${addresses.size})"
    }

    /** The words of a display name: letters and digits, whatever is between them, in lower case. */
    fun words(name: String?): Set<String> =
        name.orEmpty().lowercase().split(BETWEEN_WORDS).filterTo(LinkedHashSet()) { it.isNotEmpty() }

    /** A phone number by its digits, or as it is written when it has none. */
    fun number(text: String): String = text.filter { it.isDigit() }.ifEmpty { text.trim().lowercase() }

    /**
     * What a contact whose rows of the kinds [read] reads are [rows] is told by. Its name is in its name row, or where it has
     * none, in its nickname row: there the Nickname name mode puts the display name of a contact Proton has no structured
     * name for (PhoneFields.borrowedNickname). So a contact in either layout is told by the same name, as the old copy and
     * the new one can be in two, after a change of that mode that no sync had applied yet (R13-CON-4: such a contact never
     * found its copy, and one with neither a number nor an address none even in one layout). An email address no upload sends
     * is not among its addresses, as Proton's copy never has it (UnsentDetails.isNoAddress). Pure.
     */
    fun contentOf(rows: List<DataRow>): Content {
        fun texts(kind: String) = rows.filter { it.mimeType == kind && !UnsentDetails.isNoAddress(it) }.mapNotNull { row -> row[Data.DATA1]?.takeIf { it.isNotBlank() } }
        val name = texts(StructuredName.CONTENT_ITEM_TYPE).ifEmpty { texts(Nickname.CONTENT_ITEM_TYPE) }
        return Content(
            name.flatMapTo(LinkedHashSet()) { words(it) },
            texts(Phone.CONTENT_ITEM_TYPE).mapTo(HashSet(), ::number),
            texts(Email.CONTENT_ITEM_TYPE).mapTo(HashSet()) { it.trim().lowercase() },
        )
    }

    /**
     * For each of the [old] contacts whose copy came down, that copy among the [new] ones: one with the same content, else
     * one that has it all and more, changed on Proton since, else one of the same name's [Content.letters] that has it all.
     * Each copy answers for one old contact, so of two alike on the phone and one on Proton, one stays. Pure.
     */
    fun copies(old: Map<Long, Content>, new: Map<Long, Content>): Map<Long, Long> {
        val candidates = new.entries.filter { !it.value.isEmpty }.sortedBy { it.key }
        val taken = HashSet<Long>()
        val found = LinkedHashMap<Long, Long>()
        fun match(by: (Content) -> Any, fits: (Content, Content) -> Boolean) {
            val byKey = candidates.groupBy { by(it.value) }
            for ((id, content) in old.entries.sortedBy { it.key }) {
                if (id in found || content.isEmpty) continue
                val copy = byKey[by(content)].orEmpty().firstOrNull { it.key !in taken && fits(content, it.value) } ?: continue
                taken += copy.key
                found[id] = copy.key
            }
        }
        match(Content::name) { a, b -> a == b }
        match(Content::name) { a, b -> a.isIn(b) }
        match(Content::letters) { a, b -> a.reaches(b) }
        return found
    }

    /**
     * Of [unmapped], the contacts of [account]'s address book the orphan sweep is about to remove, those that may go; all
     * of them while no start-over's mark is there. [mapped]: the contacts with a mapping, those this run downloaded among
     * them. [byUid]: of each contact made on this phone, the one Proton's copy of its UID came down as
     * (ContactsSyncAdapter.copiesByUid), which is its new copy whatever was changed there since. Never throws.
     */
    fun mayGo(
        context: Context,
        provider: ContentProviderClient,
        account: Account,
        parentAccountName: String,
        unmapped: List<Long>,
        mapped: Set<Long>,
        byUid: () -> Map<Long, Long>,
    ): List<Long> {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = SyncPreferences.startOverContactsKey(parentAccountName)
        if (!prefs.getBoolean(key, false)) return unmapped
        val answeredKey = SyncPreferences.startOverAnsweredKey(parentAccountName)
        val answered = answeredFrom(prefs.getStringSet(answeredKey, null))
        val go = if (unmapped.isEmpty()) emptyMap() else try {
            val contents = read(provider, account)
            val before = unmapped.toHashSet()
            val made = byUid().filter { (old, copy) -> old in before && copy in mapped }
            val found = pairs(contents.filterKeys(before::contains), contents.filterKeys(mapped::contains), made, answered)
            val own = OwnRows(provider, account)
            withAllTheySay(provider, account, found, contents, holdsEdits(ContactFilterStore.load(context, parentAccountName)))
                .filter { (old, copy) -> own.carry(old, copy.id, copy.unsent) && carryOver(provider, account, old, copy.id) }.mapValues { it.value.id }
        } catch (e: Exception) {
            SyncLog.w(TAG, "The contacts of before the start-over stay for now: they could not be compared (${e.javaClass.simpleName})")
            return emptyList()
        }
        if (unmapped.isNotEmpty()) {
            SyncLog.i(TAG, "After the start-over: ${go.size} contact(s) came down again, so their old copies go; ${unmapped.size - go.size} stay, without a copy from Proton that has it all")
        }
        // Kept before the old ones go: a copy that has answered is nobody else's at the syncs to come.
        if (go.size == unmapped.size) prefs.edit().remove(key).remove(answeredKey).apply()
        else if (go.isNotEmpty()) prefs.edit().putStringSet(answeredKey, (answered + go).mapTo(HashSet()) { (old, copy) -> "$old:$copy" }).apply()
        return go.keys.toList()
    }

    /**
     * Whether a contacts sync ends before it downloads any contact: Proton's contact groups could not be read ([groupsRead]
     * false) while the start-over is still going on ([marked]) and Proton lists a contact in one ([anyInGroup]). The new copies
     * came down without their groups then. Sent like that they left those groups on Proton, whoever marked them as edited
     * (review findings CON-C-2 and CON-D-4), and written anew with their groups at the next sync, they lost what only the old
     * contact, gone by then, had (CON-D-1). Nothing is there twice meanwhile; the next sync does both. Pure.
     */
    fun waitsForGroups(marked: Boolean, groupsRead: Boolean, anyInGroup: Boolean): Boolean = marked && !groupsRead && anyInGroup

    /** [waitsForGroups] for the account whose address book is [parentAccountName]'s, by its mark. */
    fun waitsForGroups(context: Context, parentAccountName: String, groupsRead: Boolean, anyInGroup: () -> Boolean): Boolean =
        !groupsRead && PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(SyncPreferences.startOverContactsKey(parentAccountName), false) && waitsForGroups(marked = true, groupsRead, anyInGroup())

    /** The pairs [kept] names (SyncPreferences.startOverAnsweredKey), the new copy by the old contact. */
    fun answeredFrom(kept: Set<String>?): Map<Long, Long> = kept.orEmpty().mapNotNull { pair ->
        val (old, copy) = pair.split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
        (old.toLongOrNull() ?: return@mapNotNull null) to (copy.toLongOrNull() ?: return@mapNotNull null)
    }.toMap()

    /**
     * The new copy of each [old] contact: the one of its UID where it was [made] on this phone, else by what they are told by
     * ([copies]). By its content such a contact found no copy once its name, a number or an address had been changed in Proton
     * web, and stayed twice for good (review of R13-CON-2). Only a copy that is still on the phone, among the [new] ones: one
     * the user deleted there meanwhile took the old contact with it, and the contact off Proton (CON-B-1).
     *
     * [answered]: the pairs of the syncs before. A copy that answered for a contact which is gone since is no other one's: of two
     * alike, one on Proton and one the user kept on this phone, the second went at the next sync (review finding CON2-2). One
     * whose contact could not be removed is that one's still. Pure.
     */
    fun pairs(old: Map<Long, Content>, new: Map<Long, Content>, made: Map<Long, Long>, answered: Map<Long, Long> = emptyMap()): Map<Long, Long> {
        val here = answered.filter { (id, copy) -> id in old && copy in new } + made.filterValues { it in new }
        val used = here.values + answered.filterKeys { it !in old }.values
        return here + copies(old - here.keys, new - used.toSet())
    }

    /**
     * Whether a contact made on this phone, which its upload marked with its UID, is linked again to Proton's copy of that
     * UID (ContactsSyncAdapter.adoptPendingCreates): [clean], no edit or deletion of it waits, [changedSinceCreate], Proton's
     * copy changed since it was made. Such a link is recorded at the create time, so the first sync writes Proton's copy over
     * the row. While a start-over's mark is there ([startOver]), that would take what only the phone has, which is so for
     * every contact of before (R13-CON-2): the row is left to [mayGo] instead, and Proton's copy comes down beside it. One
     * with an edit waiting is linked, so that the edit is asked about and not sent as a second contact; one unchanged on
     * Proton since its create is recorded at Proton's time, and keeps its rows. Pure.
     */
    fun linksByUid(startOver: Boolean, clean: Boolean, changedSinceCreate: Boolean): Boolean = !(startOver && clean && changedSinceCreate)

    /**
     * What every contact of [account] is told by ([contentOf]), by raw contact id. A contact without such a row is not among
     * them, and one whose rows hold nothing is told by nothing: neither finds a copy.
     */
    private fun read(provider: ContentProviderClient, account: Account): Map<Long, Content> =
        rows(provider, account, "IN", TOLD_BY, arrayOf(Data.DATA1)).mapValues { contentOf(it.value) }

    /** The kinds of row [contentOf] reads. */
    private val TOLD_BY = listOf(StructuredName.CONTENT_ITEM_TYPE, Nickname.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE)

    // ---- What a contact says besides ---------------------------------------------------------------------------------

    /**
     * Whether [rules] can keep an edit made on this phone from Proton. Such an edit of a contact Proton has leaves its row
     * clean and nothing else behind (ContactsSyncAdapter.uploadModifiedContact), so only its copy shows it. The rule for
     * what no other matches never holds an upload back (FilterEvaluator).
     */
    fun holdsEdits(rules: FilterRuleSet): Boolean =
        rules.rules.any { it.enabled && it.action == RuleAction.EXCLUDE && it.appliesTo(RuleDirection.UPLOAD) }

    /** Not a column: the words of the TYPE an upload writes for a relation row (ContactFieldTypes.relationTypes). */
    private const val RELATION_TYPE = "relation type"

    /**
     * What [says] reads of each kind of row, where one of the user's rules can hold an edit back: all an upload sends of a
     * note, a postal address, a date, a website, a job, a nickname and a relation (R13-CON-1: the last three were not read).
     */
    val ALL: Map<String, List<String>> = mapOf(
        Note.CONTENT_ITEM_TYPE to listOf(Note.NOTE),
        StructuredPostal.CONTENT_ITEM_TYPE to listOf(
            StructuredPostal.FORMATTED_ADDRESS, StructuredPostal.STREET, StructuredPostal.POBOX, StructuredPostal.NEIGHBORHOOD,
            StructuredPostal.CITY, StructuredPostal.REGION, StructuredPostal.POSTCODE, StructuredPostal.COUNTRY,
        ),
        Event.CONTENT_ITEM_TYPE to listOf(Event.START_DATE),
        Website.CONTENT_ITEM_TYPE to listOf(Website.URL),
        Organization.CONTENT_ITEM_TYPE to listOf(Organization.COMPANY, Organization.DEPARTMENT, Organization.TITLE, Organization.JOB_DESCRIPTION),
        Nickname.CONTENT_ITEM_TYPE to listOf(Nickname.NAME),
        Relation.CONTENT_ITEM_TYPE to listOf(Relation.NAME, RELATION_TYPE),
    )

    /** The kinds of row and the columns [withAllTheySay] reads: for [says], a relation's type by its two columns, and for [UnsentDetails]. */
    private val COMPARED = (ALL.keys + UnsentDetails.KINDS).toList()
    private val COMPARED_BY = (ALL.values.flatten().filter { it != RELATION_TYPE } + UnsentDetails.COLUMNS).distinct().toTypedArray()

    /** What [row] holds in [column], or of a relation's type: of a [copy]'s also what a download up to 2.2.9 made of it (a manager was an assistant). */
    private fun textsOf(row: DataRow, column: String, copy: Boolean): List<String> {
        if (column != RELATION_TYPE) return listOfNotNull(row[column])
        val types = ContactFieldTypes.relationTypes(row[Relation.TYPE]?.toIntOrNull() ?: Relation.TYPE_CUSTOM, row[Relation.LABEL])
        val older = if (copy) ContactFieldTypes.relationUpTo229(types).let { ContactFieldTypes.relationTypes(it.type, it.label) } else emptyList()
        // Each once: a label without a word (a heart) is told as the text it is, which said twice was another one (CON-A-6).
        return listOf((types + older).distinct().joinToString(" "))
    }

    /**
     * What a contact's [rows] say, by the kind of row, in the columns [ALL] names for it: as words, a date by its digits and a
     * nickname whole ([UnsentDetails.letters]), so that another spelling of the same is the same. Text without either (an
     * emoji) is told as it is. [copy]: of Proton's copy, with what a download up to 2.2.9 made of the same too: a relation's
     * type, and each two words of a text run together, as its merge cut a text folded right after a space
     * (ContactDecryptor.trimmedReading).
     */
    fun says(rows: List<DataRow>, copy: Boolean = false): Map<String, Set<String>> =
        rows.filter { it.mimeType in ALL }.groupBy({ it.mimeType }, { row ->
            ALL.getValue(row.mimeType).flatMap { textsOf(row, it, copy) }.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.flatMapTo(LinkedHashSet()) { text ->
                val told = when {
                    row.mimeType == Event.CONTENT_ITEM_TYPE -> listOf(text.filter { it.isDigit() }.take(8)).filter { it.isNotEmpty() }
                    row.mimeType == Nickname.CONTENT_ITEM_TYPE -> listOf(UnsentDetails.letters(text))
                    copy -> words(text) + text.split(BETWEEN_WORDS).filter { it.isNotEmpty() }.zipWithNext { a, b -> a + b }
                    else -> words(text)
                }
                told.ifEmpty { listOf(text) }
            }
        }).mapValues { (_, each) -> each.flatten().toSet() }

    /** Whether a contact that says [copy] says everything one that says [old] does. */
    fun saysAll(copy: Map<String, Set<String>>, old: Map<String, Set<String>>): Boolean =
        old.all { (kind, words) -> copy[kind].orEmpty().containsAll(words) }

    /**
     * Whether the new [copy] of a contact, whose name is told by [name], says all the old one's rows [old] do, one of the
     * user's rules being able to keep an edit from Proton ([holdsEdits]). A nickname row can hold the name, as the Nickname
     * name mode writes it, so the copy's name counts as one of its nicknames: whole, not by its words, or a nickname that is
     * one of them would count as said (review of R13-CON-1). Pure.
     */
    fun copySaysAll(old: List<DataRow>, copy: List<DataRow>, name: String): Boolean {
        val heard = says(copy, copy = true).toMutableMap()
        heard[Nickname.CONTENT_ITEM_TYPE] = heard[Nickname.CONTENT_ITEM_TYPE].orEmpty() + name
        return saysAll(heard, says(old))
    }

    /** The new copy of an old contact, raw contact [id], and what it gets of that one's rows ([UnsentDetails]). */
    private class Copy(val id: Long, val unsent: UnsentDetails.Details)

    /**
     * Of [found], the old contacts that may go, each with its copy and what that gets of it. With [rules] (one of the user's can
     * keep an edit from Proton), only those whose copy then says everything they do ([copySaysAll]), a name, a number and an
     * address too, by which a copy found by its UID was not told ([contents]).
     */
    private fun withAllTheySay(
        provider: ContentProviderClient, account: Account, found: Map<Long, Long>, contents: Map<Long, Content>, rules: Boolean,
    ): Map<Long, Copy> {
        if (found.isEmpty()) return emptyMap()
        val rows = rows(provider, account, "IN", COMPARED, COMPARED_BY)
        val go = LinkedHashMap<Long, Copy>()
        for ((old, copy) in found) {
            val name = contents[copy]?.letters.orEmpty()
            val unsent = UnsentDetails.of(rows[old].orEmpty(), rows[copy].orEmpty(), name)
            if (rules && !(tells(contents[copy], contents[old]) && copySaysAll(rows[old].orEmpty(), unsent.on(rows[copy].orEmpty()), name))) continue
            go[old] = Copy(copy, unsent)
        }
        if (go.size < found.size) SyncLog.i(TAG, "After the start-over: ${found.size - go.size} contact(s) say more than their copies from Proton, so both stay")
        return go
    }

    /** Whether [copy] has the name, each number and each address of [old] (null: a contact that is told by nothing). Pure. */
    fun tells(copy: Content?, old: Content?): Boolean = old == null || old.isEmpty || copy != null &&
        (copy.name == old.name || copy.letters == old.letters) && copy.numbers.containsAll(old.numbers) && copy.addresses.containsAll(old.addresses)

    /** The data rows of [account]'s contacts whose kind is [among] ("IN" or "NOT IN") [kinds], by raw contact, with [columns]. */
    private fun rows(provider: ContentProviderClient, account: Account, among: String, kinds: List<String>, columns: Array<String>): Map<Long, List<DataRow>> {
        val cursor = provider.query(
            Data.CONTENT_URI, arrayOf(Data._ID, Data.RAW_CONTACT_ID, Data.MIMETYPE) + columns,
            "${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${Data.MIMETYPE} $among (${kinds.joinToString(",") { "?" }})",
            arrayOf(account.name, account.type) + kinds, Data._ID
        ) ?: throw IOException("no answer")
        return cursor.use { c ->
            val found = HashMap<Long, MutableList<DataRow>>()
            while (c.moveToNext()) {
                found.getOrPut(c.getLong(1)) { ArrayList() } += DataRow(
                    c.getLong(0), c.getString(2).orEmpty(),
                    columns.withIndex().associate { (i, column) -> column to (if (c.getType(i + 3) == Cursor.FIELD_TYPE_BLOB) null else c.getString(i + 3)) }
                )
            }
            found
        }
    }

    // ---- What is on this phone alone ---------------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private const val MESSENGER = Im.CONTENT_ITEM_TYPE

    /** An instant messenger entry by its name and its service. */
    @Suppress("DEPRECATION")
    private fun messenger(row: DataRow) = listOf(Im.DATA, Im.PROTOCOL, Im.CUSTOM_PROTOCOL).map { row[it]?.trim()?.lowercase().orEmpty() }

    /**
     * Of the rows of a contact no sync sends or writes ([old]), those its copy gets, which has the rows [copy]: each
     * instant messenger entry it lacks, and every row of a kind it has none of. One of a kind it has is the phone's own
     * doing (the maker's contacts app adds some to every contact), and would be there twice. Pure.
     */
    fun toCarry(old: List<DataRow>, copy: List<DataRow>): List<DataRow> {
        val kinds = copy.mapTo(HashSet()) { it.mimeType }
        val entries = copy.filter { it.mimeType == MESSENGER }.mapTo(HashSet(), ::messenger)
        return old.filter { row ->
            if (row.mimeType == MESSENGER) messenger(row).let { it.first().isNotEmpty() && it !in entries } else row.mimeType !in kinds
        }
    }

    /** What only this phone has of [account]'s contacts: read once, taken from each old contact to its copy ([carry]). */
    private class OwnRows(private val provider: ContentProviderClient, private val account: Account) {
        @Suppress("DEPRECATION")
        private val rows = rows(provider, account, "NOT IN", ContactsMapper.SYNCED_MIMETYPES, arrayOf(Im.DATA, Im.PROTOCOL, Im.CUSTOM_PROTOCOL))

        /** The members of each group made on this phone that Proton does not have, by the group's row. */
        private val members: Map<Long, Set<Long>> = (ContactGroupRows.read(provider, account) ?: throw IOException("no answer for the groups"))
            .filter { it.onlyOnPhone }
            .associate { it.rowId to (ContactGroupRows.members(provider, account, it.rowId) ?: throw IOException("no answer for a group")) }

        /** Takes them from the contact [old] to its [copy], and what that gets of its synced rows ([unsent]), as the sync adapter. False when that failed: [old] stays. */
        fun carry(old: Long, copy: Long, unsent: UnsentDetails.Details): Boolean = try {
            val ops = (toCarry(rows[old].orEmpty(), rows[copy].orEmpty()) + unsent.rows).mapTo(ArrayList()) { insert(it.id, copy) }
            unsent.changes.mapTo(ops) { (id, values) -> change(id, values) }
            if (unsent.written.isNotEmpty()) shown(copy, unsent.written)?.let { ops += it }
            if (ops.isNotEmpty()) provider.applyBatch(ops)
            val groups = members.filterValues { old in it && copy !in it }.keys.toList()
            if (!ContactGroupRows.addMemberships(provider, account, copy, groups)) throw IOException("the group memberships were not written")
            true
        } catch (e: Exception) {
            SyncLog.w(TAG, "Raw contact $old stays for now: what only this phone has of it could not be taken to its copy (${e.javaClass.simpleName})")
            false
        }

        /** Data row [id] of the copy with [values] in these columns. */
        private fun change(id: Long, values: Map<String, String?>): ContentProviderOperation =
            ContentProviderOperation.newUpdate(SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(Data.CONTENT_URI, id), account))
                .apply { values.forEach { (column, value) -> withValue(column, value) } }.withExpectedCount(1).build()

        /**
         * The record of what the phone shows of Proton's copy (RawContacts.SYNC3), of the contact [copy] that gets [written] of the old
         * one (ShownFields.withRows, 2.2.13); null for one without a record. As the sync adapter, so it is no edit.
         */
        private fun shown(copy: Long, written: List<DataRow>): ContentProviderOperation? =
            PhoneCopyStore(provider, account).read(copy).record?.let { record ->
                ContentProviderOperation.newUpdate(SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, copy), account))
                    .withValue(RawContacts.SYNC3, record.withRows(written).text()).withExpectedCount(1).build()
            }

        /** Data row [id] once more, for contact [copy]. Its image, if it has one, with it. */
        private fun insert(id: Long, copy: Long): ContentProviderOperation {
            val columns = arrayOf(Data.MIMETYPE) + (1..15).map { "data$it" }
            return provider.query(ContentUris.withAppendedId(Data.CONTENT_URI, id), columns, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use null
                val row = ContentProviderOperation.newInsert(SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, account)).withValue(Data.RAW_CONTACT_ID, copy)
                for ((i, column) in columns.withIndex()) {
                    when (c.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> Unit
                        Cursor.FIELD_TYPE_BLOB -> row.withValue(column, c.getBlob(i))
                        else -> row.withValue(column, c.getString(i))
                    }
                }
                row.build()
            } ?: throw IOException("a row of the contact is gone")
        }
    }

    /**
     * What Android keeps with a contact and Proton knows nothing of, taken from the contact [old] to its [copy] before
     * [old] goes: that it is a favourite, a ringtone of its own, calls sent to voicemail. Written as the sync adapter, so
     * it is no edit to upload. False when that failed: [old] stays, and the next sync tries again.
     */
    private fun carryOver(provider: ContentProviderClient, account: Account, old: Long, copy: Long): Boolean = try {
        val values = provider.query(
            ContentUris.withAppendedId(RawContacts.CONTENT_URI, old),
            arrayOf(RawContacts.STARRED, RawContacts.CUSTOM_RINGTONE, RawContacts.SEND_TO_VOICEMAIL), null, null, null
        )?.use { c ->
            ContentValues().apply {
                if (c.moveToFirst()) {
                    if (c.getInt(0) != 0) put(RawContacts.STARRED, 1)
                    c.getString(1)?.takeIf { it.isNotEmpty() }?.let { put(RawContacts.CUSTOM_RINGTONE, it) }
                    if (c.getInt(2) != 0) put(RawContacts.SEND_TO_VOICEMAIL, 1)
                }
            }
        } ?: throw IOException("no answer")
        values.size() == 0 || provider.update(
            ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(RawContacts.CONTENT_URI, account), copy), values, null, null
        ) > 0
    } catch (e: Exception) {
        SyncLog.w(TAG, "Raw contact $old stays for now: what the phone keeps with it could not be taken to its copy (${e.javaClass.simpleName})")
        false
    }
}
