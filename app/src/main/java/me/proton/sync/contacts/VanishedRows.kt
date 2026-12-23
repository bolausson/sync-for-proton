package me.proton.sync.contacts

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.provider.ContactsContract.ProviderStatus
import android.provider.ContactsContract.RawContacts
import android.provider.ContactsContract.Settings
import androidx.preference.PreferenceManager
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.db.entities.ContactSyncEntity

/**
 * The sync records whose contact is no longer in the phone's contacts storage, though nobody deleted it there (2.2.12): the
 * storage of Android's Contacts Storage app was cleared, or the provider dropped the address book. The download took such a
 * contact for unchanged, so every sync reported success over an empty address book, and each contact came back only when it
 * changed on Proton. A record named here loses its raw contact id (ContactsSyncAdapter.unlinkVanishedRows), and the header pass
 * brings the contact down again as one that is not on the phone. Nothing here says anything to Proton.
 *
 * One vanished row counts as a whole address book does: a contact deleted on the phone stays in the storage, marked as deleted,
 * until its deletion went up, so a row that is not there at all was no user's doing, and coming down again loses nothing.
 *
 * What makes that safe is that the storage answers. Where an app may not read it, Android can give an empty answer instead of
 * an error, and each sync would then write the whole address book once more. So its own state has to come with it ([State]),
 * which is one row always; the ids it did not name are asked for once more; and with any doubt nothing is done. A rename of the
 * account that stopped half way is such a doubt: the contacts are still in the address book of the old name then, and the next
 * start of the app moves them. So is an address book without any contact in a storage that was not cleared, unless its own
 * settings can be read there: whoever hides the contacts from the app hides those too.
 *
 * A cleared storage gives its ids out again, from the first. Then a record can name a contact the user made since, whose upload
 * replaced the recorded one on Proton, and whose row a full re-sync from Proton deleted ([rowsFromProton]). The rows a sync wrote
 * or sent since 2.2.10 carry its marks (RawContacts.SYNC1 to SYNC3); a new contact has none, waits to be sent, and shows another
 * name than the record keeps ([isNew]). An older version's row can look like that too once the user renames the contact, so it
 * counts only with a sign that the storage was cleared ([Known]).
 */
internal object VanishedRows {

    /** The state the contacts storage gives of itself: when it was made ([created], ms), null where it does not say. */
    class State(val created: Long?)

    /** A raw contact: whether it has a mark of a sync, whether an edit or a deletion of it waits, and the name it shows. */
    class Row(val marked: Boolean, val dirty: Boolean, val name: String?)

    /**
     * What the app knows of the storage: State.created at the last look ([createdBefore]), when the last contacts sync ended
     * ([lastSync], ms), and when the app was first installed on this phone ([installed], ms).
     */
    class Known(val createdBefore: Long?, val lastSync: Long?, val installed: Long?) {

        /** Whether the storage made at [created] was cleared since; null where neither says so, nor the last look that it was not. */
        fun cleared(created: Long?): Boolean? = when {
            createdBefore != null -> created != null && created != createdBefore
            created != null && lastSync != null && created > lastSync -> true
            // One older than the app was never cleared under it.
            created != null && installed != null && created < installed -> false
            else -> null
        }

        /** Whether the storage is younger than the app: it was cleared once since, so its ids may have been given out twice. */
        fun youngerThanApp(created: Long?): Boolean = created != null && installed != null && created > installed

        companion object {
            fun of(context: Context, prefs: SharedPreferences, accountName: String) = Known(
                prefs.getLong(SyncPreferences.contactStorageCreatedKey(accountName), 0L).takeIf { it > 0 },
                prefs.getLong(SyncPreferences.lastSyncKey(accountName, "contacts"), 0L).takeIf { it > 0 },
                try { context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime.takeIf { it > 0 } } catch (e: Exception) { null },
            )
        }
    }

    /**
     * What was found: the [records] whose row is not theirs, the raw contacts that are [gone], of those asked about, those that
     * are contacts made on the phone since ([new]), and those a record lost that no other names, with nothing waiting ([left]).
     */
    class Found(val records: List<ContactSyncEntity>, val gone: Set<Long>, val new: Set<Long>, val left: Set<Long>, val state: State)

    /** The contacts storage as this look asks it, each answer null where it gives none ([PhoneStorage]). */
    interface Storage {
        fun state(): State?

        /** Whether it knows the address book's own settings, which each sync writes first where there are none (AccountProvisioner). */
        fun knowsBook(): Boolean

        /** The address book's raw contacts, those deleted on the phone too. */
        fun rows(): Map<Long, Row>?

        /** Of [ids] those there after all: in this address book, or in one that is not known to be another account's. */
        fun there(ids: List<Long>): Set<Long>?
    }

    /**
     * The records of [records] that lost their row in the address book, and which of [others], raw contacts the app keeps
     * something else about, are gone. Null where the storage gave no sure answer.
     */
    fun find(storage: Storage, records: List<ContactSyncEntity>, others: Set<Long>, known: Known): Found? = try {
        val state = storage.state()
        val rows = if (state == null) null else storage.rows()
        if (state == null || rows == null) null else {
            val cleared = known.cleared(state.created)
            val (lost, new) = lost(records, rows, cleared, known.youngerThanApp(state.created), lookedBefore = known.createdBefore != null)
            val gone = (lost.mapNotNull { it.androidRawContactId } + others).filterTo(LinkedHashSet()) { it !in rows }
            val sure = (rows.isNotEmpty() || gone.isEmpty() || cleared == true || storage.knowsBook()) && gone.chunked(CHUNK).all { ids -> storage.there(ids)?.isEmpty() == true }
            val named = (records - lost.toSet()).mapTo(HashSet()) { it.androidRawContactId }
            val left = lost.mapNotNull { it.androidRawContactId }.filterTo(HashSet()) { it !in named && rows[it]?.dirty == false }
            if (sure) Found(lost, gone, new, left, state) else null
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Of [records] those whose raw contact is not theirs, by [rows], the address book's raw contacts (deleted ones too), and the
     * raw contacts of these that are new; [cleared]: Known.cleared.
     *  - The row is not there.
     *  - Two records name one row, as a contact downloaded into a cleared storage got the id of another under 2.2.11: all but the
     *    one whose name the row shows. Where it shows none of theirs all of them, and their contacts come down again.
     *  - The row is a new contact ([isNew]): of a storage that is another one than at the last look ([lookedBefore]: there was one; the rows of this
     *    version are marked), whatever its name; else only one of quite another name, and where the storage is [younger] than the app. Not every row of an older
     *    version has a mark, so without either a contact renamed on the phone would go up twice.
     */
    fun lost(records: List<ContactSyncEntity>, rows: Map<Long, Row>, cleared: Boolean?, younger: Boolean, lookedBefore: Boolean): Pair<List<ContactSyncEntity>, Set<Long>> {
        val named = records.filter { it.androidRawContactId != null }
        val (there, gone) = named.partition { it.androidRawContactId in rows }
        fun row(record: ContactSyncEntity) = rows.getValue(record.androidRawContactId!!)
        val twice = there.groupBy { it.androidRawContactId }.values.filter { it.size > 1 }.flatMapTo(HashSet()) { same ->
            val own = same.singleOrNull { it.serverFn != null && it.serverFn == row(it).name } ?: same.singleOrNull { isAlike(row(it).name, it.serverFn) }
            same - listOfNotNull(own).toSet()
        }
        val new = when (cleared) {
            true -> there.filter { isNew(row(it)) && (lookedBefore || it.serverFn == null || it.serverFn != row(it).name) }
            false -> emptyList()
            null -> if (!younger) emptyList()
                else there.filter { isNew(row(it)) && it.serverFn != null && !isAlike(row(it).name, it.serverFn) }
        }
        return gone + there.filter { it in twice || it in new } to new.mapNotNullTo(HashSet()) { it.androidRawContactId }
    }

    private fun isNew(row: Row): Boolean = !row.marked && row.dirty

    /** Whether one of the two names has all the words of the other: Android shows a contact by a part of its name on Proton. */
    private fun isAlike(shown: String?, proton: String?): Boolean {
        val (a, b) = StartOverContacts.words(shown) to StartOverContacts.words(proton)
        return a.isNotEmpty() && b.isNotEmpty() && (a.containsAll(b) || b.containsAll(a))
    }

    /**
     * The raw contacts [records] name in [account]'s address book, for a path that takes the contacts from Proton off the phone:
     * without those of new contacts, which exist nowhere else (after a clearing no sync has seen). All of them where the storage
     * gives no sure answer, as before.
     */
    fun rowsFromProton(context: Context, account: Account, parentAccountName: String, records: List<ContactSyncEntity>): List<Long> {
        val storage = PhoneStorage(context, account, parentAccountName) { uri, columns, where, args -> context.contentResolver.query(uri, columns, where, args, null) }
        val new = find(storage, records, emptySet(), Known.of(context, PreferenceManager.getDefaultSharedPreferences(context), parentAccountName))?.new.orEmpty()
        if (new.isNotEmpty()) SyncLog.i("ContactsSync", "${new.size} contact(s) made on this phone after its contacts storage was cleared stay on it")
        return records.mapNotNull { it.androidRawContactId }.filter { it !in new }
    }

    private const val CHUNK = 400

    /** The address book [account] of the account [parentAccountName], asked by [query] (uri, columns, selection, its arguments). */
    class PhoneStorage(
        context: Context, private val account: Account, parentAccountName: String,
        private val query: (Uri, Array<String>, String?, Array<String>?) -> Cursor?,
    ) : Storage {

        /** The names of the address books of the app's other accounts. */
        private val othersBooks by lazy {
            val accounts = AccountManager.get(context)
            accounts.getAccountsByType(account.type)
                .filter { book -> accounts.getUserData(book, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME).let { it != null && it != parentAccountName } }
                .mapTo(HashSet()) { it.name }
        }

        /** None either while the storage says that it is busy. */
        override fun state(): State? =
            query(ProviderStatus.CONTENT_URI, arrayOf(ProviderStatus.STATUS, ProviderStatus.DATABASE_CREATION_TIMESTAMP), null, null)?.use { c ->
                if (!c.moveToFirst() || c.isNull(0) || c.getInt(0) == ProviderStatus.STATUS_BUSY) null
                else State(if (c.isNull(1)) null else c.getLong(1).takeIf { it > 0 })
            }

        override fun knowsBook(): Boolean = query(
            Settings.CONTENT_URI, arrayOf(Settings.ACCOUNT_NAME), "${Settings.ACCOUNT_NAME} = ? AND ${Settings.ACCOUNT_TYPE} = ?", arrayOf(account.name, account.type)
        )?.use { it.moveToFirst() } == true

        override fun rows(): Map<Long, Row>? = query(
            RawContacts.CONTENT_URI,
            arrayOf(RawContacts._ID, RawContacts.SYNC1, RawContacts.SYNC2, RawContacts.SYNC3, RawContacts.DIRTY, RawContacts.DISPLAY_NAME_PRIMARY),
            "${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.ACCOUNT_TYPE} = ?", arrayOf(account.name, account.type)
        )?.use { c ->
            HashMap<Long, Row>().also { while (c.moveToNext()) it[c.getLong(0)] = Row((1..3).any { i -> !c.isNull(i) }, c.getInt(4) != 0, c.getString(5)) }
        }

        override fun there(ids: List<Long>): Set<Long>? = query(
            RawContacts.CONTENT_URI, arrayOf(RawContacts._ID, RawContacts.ACCOUNT_NAME),
            "${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts._ID} IN (${ids.joinToString(",") { "?" }})",
            (listOf(account.type) + ids.map { it.toString() }).toTypedArray()
        )?.use { c -> HashSet<Long>().also { while (c.moveToNext()) if (c.getString(1) == account.name || c.getString(1) !in othersBooks) it += c.getLong(0) } }
    }
}
