package me.proton.sync.contacts

import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import me.proton.sync.contacts.VanishedRows.Known
import me.proton.sync.contacts.VanishedRows.Row
import me.proton.sync.contacts.VanishedRows.State
import me.proton.sync.db.entities.ContactSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2.2.12: once Android's Contacts Storage was cleared, every contacts sync reported success over an empty address book, and a
 * contact made on the phone then replaced another one on Proton. Made-up names and ids only.
 */
class VanishedRowsTest {

    private val account = "gone-a@example.test"
    private fun record(name: String, raw: Long?) =
        ContactSyncEntity(accountName = account, protonContactId = name, androidRawContactId = raw, lastModified = 100, serverFn = name)

    /** A row a sync wrote, one of 2.2.9 or older, the two edited, and one made on the phone. */
    private fun ours(name: String?, dirty: Boolean = false) = Row(marked = true, dirty, name)
    private fun older(name: String?, dirty: Boolean = false) = Row(marked = false, dirty, name)
    private fun made(name: String?) = Row(marked = false, dirty = true, name)

    /** The contacts storage: its raw contacts, and when it was made. */
    private class Phone(vararg rows: Pair<Long, Row>, val created: Long? = 1) : VanishedRows.Storage {
        val rows = rows.toMap()
        val asked = mutableListOf<Int>()
        override fun state(): State? = State(created)
        override fun knowsBook() = true
        override fun rows() = rows
        override fun there(ids: List<Long>): Set<Long>? {
            asked += ids.size
            return rows.keys.intersect(ids.toSet())
        }
    }

    /** One that answers so, whatever is asked. */
    private class Answers(val state: State?, val rows: () -> Map<Long, Row>?, val there: Set<Long>? = emptySet(), val book: Boolean = true) : VanishedRows.Storage {
        override fun state() = state
        override fun knowsBook() = book
        override fun rows() = rows.invoke()
        override fun there(ids: List<Long>) = there
    }

    /** The last look found the storage made at 1; the app was installed at 10. */
    private val looked = Known(createdBefore = 1, lastSync = 50, installed = 10)

    /** No look yet, as after the update to this version; the last sync ended at 50. */
    private val first = Known(createdBefore = null, lastSync = 50, installed = 10)

    private fun find(phone: VanishedRows.Storage, known: Known, vararg records: ContactSyncEntity) = VanishedRows.find(phone, records.toList(), emptySet(), known)
    private fun lost(phone: VanishedRows.Storage, known: Known, vararg records: ContactSyncEntity): Set<String>? =
        find(phone, known, *records)?.records?.mapTo(HashSet()) { it.protonContactId }

    private val anna = record("Anna Sample", 1)
    private val ben = record("Ben Sample", 2)
    private val cora = record("Cora Sample", 3)

    @Test
    fun `a contact whose row is not there is named, one or all, and one deleted on the phone or never on it is not`() {
        val all = arrayOf(anna, ben, record("ruled out", null))
        for (known in listOf(looked, first)) {
            // A deleted one is in the storage until its deletion went up.
            assertEquals(emptySet<String>(), lost(Phone(1L to ours("Anna Sample"), 2L to ours("Ben Sample", dirty = true)), known, *all))
            assertEquals(setOf("Ben Sample"), lost(Phone(1L to ours("Anna Sample")), known, *all))
            assertEquals(setOf("Anna Sample", "Ben Sample"), lost(Phone(), known, *all))
            assertEquals(setOf("Anna Sample", "Ben Sample"), lost(Phone(created = null), known, *all))
        }
    }

    @Test
    fun `without a sure answer nothing is named`() {
        val book = arrayOf(anna, ben)
        val half = { mapOf(1L to ours("Anna Sample")) }
        // An app that may not read the contacts can get an empty answer to everything: its state is missing then too.
        assertNull(lost(Answers(null, { emptyMap() }), looked, *book))
        assertNull(lost(Answers(State(1), { null }), looked, *book))
        assertNull(lost(Answers(State(1), { throw SecurityException("no permission") }), looked, *book))
        // Half an answer: asked for by its id, the missing one is there, or no answer comes.
        assertNull(lost(Answers(State(1), half, setOf(2L)), looked, *book))
        assertNull(lost(Answers(State(1), half, null), looked, *book))
        // A rename that stopped half way: all are still in the address book of the old name.
        assertNull(lost(Answers(State(1), { emptyMap() }, setOf(1L, 2L)), looked, *book))
        assertEquals(setOf("Anna Sample", "Ben Sample"), lost(Answers(State(1), { emptyMap() }), looked, *book))
        // No contact at all, and not even the address book's settings, which this sync wrote: they are hidden. Not so once it was cleared.
        for (known in listOf(looked, first)) assertNull(lost(Answers(State(1), { emptyMap() }, book = false), known, *book))
        assertEquals(setOf("Anna Sample", "Ben Sample"), lost(Answers(State(60), { emptyMap() }, book = false), first, *book))
        assertEquals(setOf("Ben Sample"), lost(Answers(State(1), half, book = false), looked, *book))
    }

    @Test
    fun `a large address book is asked about in pieces`() {
        val phone = Phone()
        assertEquals(1001, lost(phone, looked, *(1L..1001L).map { record("c$it", it) }.toTypedArray())!!.size)
        assertEquals(listOf(400, 400, 201), phone.asked)
    }

    @Test
    fun `a contact made in a cleared storage is not taken for the one that had its id`() {
        // Its upload replaced Anna on Proton. The storage says that it is another one than at the last look, or since the last sync.
        for (known in listOf(looked, first)) {
            val found = find(Phone(1L to made("Zoe Phone"), created = 60), known, anna)!!
            assertEquals(listOf(anna), found.records)
            assertEquals("spared by a wipe, and nothing to wait for", setOf(1L) to emptySet<Long>(), found.new to found.left)
            // Also beside a contact that came down into the new storage already, or with every row of the book made anew.
            assertEquals(setOf("Anna Sample"), lost(Phone(1L to made("Zoe Phone"), 2L to ours("Ben Sample"), created = 60), known, anna, ben))
            assertEquals(setOf("Anna Sample", "Ben Sample"), lost(Phone(1L to made("Zoe Phone"), 2L to made("Yan Phone"), created = 60), known, anna, ben))
            // One with nothing waiting is no contact made on the phone.
            assertEquals(emptySet<String>(), lost(Phone(1L to older("Anna Sample"), 2L to ours("Ben Sample", dirty = true), created = 60), known, anna, ben))
        }
        // Typed in again under its old name, it got its old id: its upload took what it lacks off Proton. Known where a look came before.
        assertEquals(setOf("Anna Sample"), lost(Phone(1L to made("Anna Sample"), created = 60), looked, anna))
        assertEquals(emptySet<String>(), lost(Phone(1L to made("Anna Sample"), created = 60), first, anna))
    }

    @Test
    fun `cleared and synced under 2_2_11 already, it is told by a storage younger than the app`() {
        // Cora came back then, Anna and Ben did not; now a contact is made, and the update comes.
        val rows = arrayOf(1L to ours("Cora Sample"), 2L to made("Zoe Phone"))
        assertEquals(setOf("Anna Sample", "Ben Sample"), lost(Phone(*rows, created = 30), first, anna, ben, record("Cora Sample", 1)))
        assertEquals(setOf("Ben Sample", "Dora Sample"), lost(Phone(*rows, created = 30), first, ben, record("Cora Sample", 1), record("Dora Sample", 9)))
        // No other sign is needed: every old id may be taken again.
        assertEquals(setOf("Ben Sample"), lost(Phone(*rows, created = 30), first, ben, record("Cora Sample", 1)))
        // In one older than the app, one the last look knows, or one that does not say when it was made, no id counts as given twice.
        for (created in listOf(1L, null)) assertEquals(emptySet<String>(), lost(Phone(*rows, created = created), first, ben, record("Cora Sample", 1)))
        assertEquals(setOf("Dora Sample"), lost(Phone(*rows), looked, ben, record("Cora Sample", 1), record("Dora Sample", 9)))
    }

    @Test
    fun `the contacts of an older version keep their rows, however many others are gone`() {
        // Straight from 2.2.9, no row has a mark. One was edited, one renamed, one deleted, none sent; all went up as others or not at all.
        val old = Known(createdBefore = null, lastSync = 50, installed = null)
        val rows = arrayOf(1L to older("Anna Sample", dirty = true), 2L to older("Quite Another", dirty = true), 3L to older("Cora Sample"))
        val gone = (4L..9L).map { record("Gone $it", it) }.toTypedArray()
        for (known in listOf(old, first, looked)) {
            val found = find(Phone(*rows), known, anna, ben, cora, *gone)!!
            assertEquals(gone.toSet(), found.records.toSet())
            assertEquals(emptySet<Long>(), found.new + found.left)
        }
        // In a storage younger than the app, a name Android made of Proton's is no other one.
        assertEquals(setOf("Gone 4"), lost(Phone(1L to older("Max Mustermann", dirty = true), created = 30), first, record("Dr. Max Erik Mustermann", 1), gone[0]))
    }

    @Test
    fun `of two records of one row the one whose name it shows keeps it`() {
        val doubled = record("Ben Sample", 1)
        for (dirty in listOf(false, true)) {
            assertEquals(setOf("Ben Sample"), lost(Phone(1L to ours("Anna Sample", dirty)), looked, anna, doubled))
            assertEquals(setOf("Dr. Ben Sample"), lost(Phone(1L to ours("Anna", dirty)), looked, anna, record("Dr. Ben Sample", 1)))
        }
        // It shows neither: both come down again, and the row stays until they are there, or goes up as a contact of its own.
        val neither = find(Phone(1L to ours("Quite Another")), looked, anna, doubled)!!
        assertEquals(setOf(anna, doubled) to setOf(1L), neither.records.toSet() to neither.left)
        assertEquals(emptySet<Long>(), find(Phone(1L to ours("Quite Another", dirty = true)), looked, anna, doubled)!!.left)
        // Named once, also where the row is gone.
        assertEquals(listOf(anna, doubled), find(Phone(2L to ours("Cora Sample")), looked, anna, doubled, record("Cora Sample", 2))!!.records)
    }

    @Test
    fun `what the app knows of the storage`() {
        assertEquals(true, looked.cleared(2))
        assertEquals(false, looked.cleared(1))
        assertEquals("it does not say any more", false, looked.cleared(null))
        assertEquals("made after the last sync", true, first.cleared(51))
        assertEquals("older than the app", false, first.cleared(9))
        assertNull(first.cleared(50))
        assertNull(first.cleared(null))
        assertNull(Known(null, null, null).cleared(50))
        assertEquals(listOf(true, false, false), listOf(50L, 9L, null).map { first.youngerThanApp(it) })
        assertFalse(Known(null, 50, null).youngerThanApp(50))
        val prefs = FakePrefs()
        prefs.edit().putLong("last_contacts_sync_$account", 7).apply()
        assertEquals(7L, prefs.getLong(SyncPreferences.lastSyncKey(account, "contacts"), 0))
        assertTrue(source("contacts/VanishedRows.kt").contains("context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime.takeIf { it > 0 }"))
    }

    @Test
    fun `what the app keeps of other raw contacts goes only with those that are gone`() {
        val found = VanishedRows.find(Phone(1L to ours("Anna Sample"), 7L to made("Zoe Phone")), listOf(anna), setOf(7L, 8L), looked)!!
        assertEquals(setOf(8L), found.gone)
        assertTrue(found.records.isEmpty())
    }

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n").replace(Regex("\\s+"), " ")

    @Test
    fun `it is wired in before the sync reads its records, in one step, says nothing to Proton, and its key is the account's`() {
        val adapter = source("contacts/ContactsSyncAdapter.kt")
        assertTrue(adapter.contains("unlinkVanishedRows(account, parentAccountName, provider) adoptPendingCreates(account, parentAccountName, provider, headers)"))
        val unlink = adapter.substringAfter("private suspend fun unlinkVanishedRows(").substringBefore("private suspend fun settleLostAnswers(")
        val waits = unlink.indexOf("if (found.left.isNotEmpty()) prefs.edit().putBoolean(SyncPreferences.startOverContactsKey(parentAccountName), true).commit()")
        val step = unlink.indexOf("contactSyncDao.upsertAll(found.records.map { it.copy(androidRawContactId = null, sentCards = null) })")
        assertTrue(unlink, waits in 0 until step)
        assertFalse(unlink.contains("apiClient") || unlink.contains("deleteByProtonId") || unlink.contains(".upsert("))
        // A row under another address book's name is there still, unless that is another account's.
        val storage = source("contacts/VanishedRows.kt")
        assertTrue(storage.contains("accounts.getUserData(book, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME).let { it != null && it != parentAccountName }"))
        assertTrue(storage.contains("if (c.getString(1) == account.name || c.getString(1) !in othersBooks) it += c.getLong(0)"))
        // The settings [Storage.knowsBook] asks for are written before the sync proper.
        val run = adapter.substringAfter("private fun doPerformSync(")
        assertTrue(run.indexOf("ensureContactsSettings(context, account, created = false)") in 0 until run.indexOf("performContactsSync(account, parentAccountName, provider, syncResult)"))
        val key = SyncPreferences.contactStorageCreatedKey(account)
        assertEquals(mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf("other@example.test")))
        assertEquals("contact_storage_created_renamed", SyncPreferences.renamedAccountKey(key, account, "renamed"))
        assertFalse(BackupSettings.isExportable(key))
    }

    @Test
    fun `the one-time look for missing groups ends although a contact's row is gone from the phone (B-125)`() {
        // Under 2.2.11 the record went on naming the row: its groups were missing for good, no write could give them back, and every
        // sync looked at every contact again.
        fun missing(record: ContactSyncEntity) = ContactGroupLinks.missingGroups(
            record.serverLabels, "friends", mapOf("friends" to 81L), emptySet(), memberOf = emptySet(), groupRows = setOf(81L), edited = false, mayDiffer = false
        )
        val gone = ben.copy(serverLabels = "friends")
        assertEquals(setOf(81L), missing(gone)!!.add)
        // Since 2.2.12 the look for vanished contacts takes the row's id out of such a record first, and the look passes it over.
        val phone = Phone(1L to ours("Anna Sample"))
        assertEquals(listOf("Ben Sample"), find(phone, looked, anna, gone)!!.records.map { it.protonContactId })
        val adapter = source("contacts/ContactsSyncAdapter.kt")
        val sync = adapter.substringAfter("private suspend fun performContactsSync(").substringBefore("private suspend fun resignLegacyCards(")
        val steps = listOf("settleLostAnswers(account, parentAccountName, provider, allContacts)", "val existingMappings = contactSyncDao.getAllByAccount(parentAccountName)", "contactsWithGroupDrift(")
            .map { sync.indexOf(it) }
        assertTrue("$steps", steps.none { it < 0 } && steps == steps.sorted())
        assertTrue(adapter.substringAfter("private fun giveBackGroups(").contains("for ((id, mapping) in mappings) { val raw = mapping.androidRawContactId ?: continue"))
        // Where the storage gives no sure answer (the contacts are in the address book of the account's old name still, say) no record
        // loses its row, and the look goes on: ended there, those contacts would never get their groups back.
        assertEquals(null, find(Answers(State(1), { phone.rows }, there = setOf(2L)), looked, anna, gone))
    }

    @Test
    fun `a wipe before any sync leaves a contact made on the phone since the clearing`() {
        for (path in listOf("SyncedDataRemover.kt", "settings/SyncSettingsActivity.kt", "backup/ImportManager.kt")) {
            assertTrue(path, source(path).contains("me.proton.sync.contacts.VanishedRows.rowsFromProton("))
            assertFalse(path, source(path).contains("mapNotNull { it.androidRawContactId }"))
        }
    }

    @Test
    fun `a large deletion on Proton is judged by the contacts on the phone, and a record of one that is nowhere goes`() {
        val gone = (1..10).map { "c$it" }
        // Twelve more records without a row had ten of fourteen contacts go without a question.
        assertEquals(10, RemoteDeletionGuard.planRemovals(gone, emptySet(), emptySet(), 4, 14).hold.size)
        assertEquals(0, RemoteDeletionGuard.planRemovals(gone, emptySet(), emptySet(), 4, 26).hold.size)
        val removals = source("contacts/ContactsSyncAdapter.kt").substringAfter("private suspend fun applyServerDeletions(")
        assertTrue(removals.contains("val onPhone = existingMappings.values.count { it.androidRawContactId != null }"))
        assertTrue(removals.contains("serverContactIds.size, onPhone )"))
        assertTrue(removals.contains(
            "if (serverContactIds.isNotEmpty()) for ((protonId, mapping) in existingMappings) { " +
                "if (mapping.androidRawContactId == null && protonId !in serverContactIds) contactSyncDao.deleteByProtonId(parentAccountName, protonId) }"
        ))
    }
}
