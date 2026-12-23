package me.proton.sync.contacts

import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import me.proton.sync.contacts.ContactDeletionFailures.Notice
import me.proton.sync.contacts.ContactReadFailures.OnPhone
import me.proton.sync.db.entities.ContactSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2.2.12: one contact Proton answers with a server error for good failed every contacts sync. It fails the first ones, then
 * a lasting notice names it. Made-up accounts and ids only.
 */
class ContactReadFailuresTest {

    private val account = "read-a@example.test"
    private val prefs = FakePrefs()
    private val hour = ContactReadFailures.SPACING_MS
    private var clock = 1_000_000_000_000L

    /** An address book of a hundred. By default a sync asks for nothing but the contacts that then do not come down. */
    private val listed = 100

    /** One sync, [after] the one before, in which the contacts [unread] got these answers: its failure's status, and the notice's verdict. */
    private fun sync(unread: Map<String, Int>, after: Long = hour, shown: Boolean = true, asked: Int = unread.size): Pair<Int?, Notice> {
        clock += after
        val outcome = ContactReadFailures.settle(ContactReadFailures.counts(prefs, account), unread, ContactReadFailures.Asked(asked, listed), clock)
        ContactReadFailures.store(prefs, account, outcome.counts)
        val now = ContactReadFailures.givenUp(outcome.counts)
        val notice = ContactDeletionFailures.noticeOf(ContactReadFailures.noticedIds(prefs, account), now) { shown }
        ContactReadFailures.rememberNoticed(prefs, account, now)
        return outcome.failsWith to notice
    }

    @Test
    fun `one contact Proton cannot give fails the first syncs only, then the notice names it until it comes down`() {
        val one = mapOf("c1==" to 500)
        assertEquals(500 to Notice.CANCEL, sync(one))
        assertEquals(500 to Notice.CANCEL, sync(one))
        assertEquals(null to Notice.POST, sync(one))
        repeat(5) { assertEquals(null to Notice.KEEP, sync(one)) }
        // Down at last, or no longer wanted: forgotten, and a later failure is a first one again.
        assertEquals(null to Notice.CANCEL, sync(emptyMap()))
        assertTrue(prefs.values.isEmpty())
        assertEquals(500 to Notice.CANCEL, sync(one))
    }

    @Test
    fun `retries within the hour count once, so a short trouble of Proton's gives no contact up`() {
        val one = mapOf("c1==" to 503)
        repeat(30) { assertEquals(503, sync(one, after = 60_000).first) }
        assertEquals(1, ContactReadFailures.counts(prefs, account).getValue("c1==").count)
        // A phone clock set back does not hold the count.
        assertEquals(2, ContactReadFailures.struck(ContactReadFailures.Strikes(1, clock), clock - 5).count)
    }

    @Test
    fun `several contacts Proton cannot give are given up too, once it went on for a day`() {
        val three = mapOf("c1==" to 500, "c2==" to 500, "c3==" to 502)
        // All others are on the phone: hourly syncs that ask for these alone.
        repeat(24) { assertEquals("sync $it", 500 to Notice.CANCEL, sync(three)) }
        assertEquals(null to Notice.POST, sync(three))
        assertEquals(null to Notice.KEEP, sync(three))
        assertEquals(three.keys, ContactReadFailures.noticedIds(prefs, account))
        // One comes down: the notice goes on with the others.
        assertEquals(null to Notice.POST, sync(three - "c2=="))
        assertEquals(setOf("c1==", "c3=="), ContactReadFailures.noticedIds(prefs, account))
        assertEquals(null to Notice.CANCEL, sync(emptyMap()))
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun `where most of the contacts asked for came down, a few that did not are counted as one is`() {
        val two = mapOf("c1==" to 500, "c2==" to 500)
        assertEquals(500, sync(two, asked = 100).first)
        assertEquals(500, sync(two, asked = 8).first)
        assertEquals(null to Notice.POST, sync(two, asked = 8))
    }

    @Test
    fun `an address book Proton cannot give is not given up, however often`() {
        // Its list comes down, and none of the contacts, or half of them: a first sync, or one that asks for many.
        for (asked in listOf(100, 26)) repeat(100) {
            assertEquals(503 to Notice.CANCEL, sync((1..asked).associate { i -> "c$i" to 503 }))
        }
        repeat(100) { assertEquals(503, sync((1..50).associate { i -> "c$i" to 503 }, asked = 100).first) }
        assertTrue(ContactReadFailures.counts(prefs, account).isEmpty())
        // Nor bit by bit: those given up count too.
        val some = (1..25).associate { i -> "c$i" to 503 }
        repeat(25) { sync(some) }
        assertEquals(25, ContactReadFailures.givenUp(ContactReadFailures.counts(prefs, account)).size)
        repeat(50) { assertEquals(503, sync(some + mapOf("c26" to 503, "c27" to 503)).first) }
        // A trouble that ends between two syncs starts every count again.
        ContactReadFailures.store(prefs, account, emptyMap())
        repeat(100) { i -> assertEquals(503, sync(if (i % 20 == 0) mapOf("z" to 503) else mapOf("c1==" to 503, "c2==" to 503)).first) }
    }

    @Test
    fun `the notice for many names some, those missing on the phone first, and says how many more`() {
        fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace(Regex("\\s+"), " ")
        assertTrue(source("contacts/ContactsSyncAdapter.kt").contains("ContactReadFailures.OnPhone.of(existingMappings[it.id], it.modifyTime) }.sortedBy { it.second }"))
        assertEquals(listOf(OnPhone.MISSING, OnPhone.OLDER, OnPhone.CURRENT), OnPhone.entries)
        val helper = source("SyncNotificationHelper.kt")
        assertTrue(helper.contains("contacts.take(UNREAD_NAMED).map { (name, onPhone) ->"))
        assertTrue(helper.contains("more = (contacts.size - UNREAD_NAMED).coerceAtLeast(0),"))
        assertTrue(helper.contains("if (more > 0) \"\\n\" + Plurals.text(context, R.plurals.contact_filter_preview_and_more, more, more) else \"\""))
    }

    @Test
    fun `an answer about the connection or the session fails every sync, also for a contact given up`() {
        for (code in listOf(401, 408, 429, 422)) repeat(5) { assertEquals(code, sync(mapOf("c1==" to code)).first) }
        repeat(3) { sync(mapOf("c1==" to 500)) }
        assertNull(sync(mapOf("c1==" to 500)).first)
        // Its place in the notice stays meanwhile.
        assertEquals(429 to Notice.KEEP, sync(mapOf("c1==" to 429)))
        assertEquals(401, sync(mapOf("c1==" to 500, "c2==" to 401)).first)
        assertEquals(setOf("c1=="), ContactReadFailures.counts(prefs, account).keys)
    }

    @Test
    fun `a second such contact gets its own three beside the one given up`() {
        repeat(3) { sync(mapOf("c1==" to 500)) }
        val both = mapOf("c1==" to 500, "c2==" to 504)
        assertEquals(504 to Notice.KEEP, sync(both))
        assertEquals(504 to Notice.KEEP, sync(both))
        assertEquals(null to Notice.POST, sync(both))
        assertEquals(setOf("c1==", "c2=="), ContactReadFailures.noticedIds(prefs, account))
    }

    @Test
    fun `the notice says what the phone has of it`() {
        val known = ContactSyncEntity(accountName = account, protonContactId = "c1==", androidRawContactId = 7, lastModified = 100)
        assertEquals(OnPhone.MISSING, OnPhone.of(null, 100))
        assertEquals(OnPhone.MISSING, OnPhone.of(known.copy(androidRawContactId = null), 100))
        assertEquals(OnPhone.OLDER, OnPhone.of(known, 101))
        assertEquals(OnPhone.CURRENT, OnPhone.of(known, 100))
    }

    @Test
    fun `a server error that stops the one-time re-sign at every sync fails the first ones only`() {
        assertTrue(ContactReadFailures.resignStopFailsRun(prefs, account, clock))
        assertTrue(ContactReadFailures.resignStopFailsRun(prefs, account, clock + 1))
        assertTrue(ContactReadFailures.resignStopFailsRun(prefs, account, clock + hour))
        assertFalse(ContactReadFailures.resignStopFailsRun(prefs, account, clock + 2 * hour))
        assertFalse(ContactReadFailures.resignStopFailsRun(prefs, account, clock + 2 * hour + 1))
        ContactReadFailures.resignWentThrough(prefs, account)
        assertTrue(ContactReadFailures.resignStopFailsRun(prefs, account, clock + 3 * hour))
        ContactCardResignPass.State.forget(prefs, account)
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun `the keys belong to their account, go with a removal, move with a rename, and never reach a backup`() {
        for (key in listOf(
            SyncPreferences.contactReadStrikesKey(account), SyncPreferences.contactReadNoticedKey(account),
            SyncPreferences.contactCardResignStopsKey(account),
        )) {
            assertEquals(mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf("other@example.test")))
            assertEquals(key.removeSuffix(account) + "renamed", SyncPreferences.renamedAccountKey(key, account, "renamed"))
            assertFalse(key, BackupSettings.isExportable(key))
        }
        assertEquals(emptyMap<String, ContactReadFailures.Strikes>(), ContactReadFailures.parse(setOf("", "x:1:c", "1:0:c", "1:1:", "1:1")))
    }

    @Test
    fun `it is wired into the sync, a rename and a removal`() {
        fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n").replace(Regex("\\s+"), " ")
        val adapter = source("contacts/ContactsSyncAdapter.kt")
        assertTrue(adapter.contains(
            "val fetched = fetchContactDetails(parentAccountName, toFetch) settleUnreadContacts(parentAccountName, toFetch, existingMappings)"
        ))
        assertTrue(adapter.contains(
            "outcome.failsWith?.let { code -> runNotes?.downloadFailed(if (code == 401) null else \"Failed to fetch contacts from server: HTTP \$code\") }"
        ))
        assertTrue(source("contacts/ContactCardResignPass.kt").contains(
            "if (serverError && !ContactReadFailures.resignStopFailsRun(prefs(), accountName, System.currentTimeMillis())) return syncResult.stats.numIoExceptions++"
        ))
        val app = source("ProtonSyncApp.kt")
        assertTrue(app.contains("me.proton.sync.contacts.ContactReadFailures.forgetNoticed(prefsForHolds, oldParent.name)"))
        assertTrue(app.substringAfter("for (name in stale) {").contains("SyncNotificationHelper.cancelContactsUnread(this, name)"))
    }

    @Test
    fun `a contact that comes down at a later read of the run counts nothing`() {
        val notes = ContactsRunNotes(emptyList())
        notes.notRead("a", 500); notes.notRead("b", 500)
        notes.readAfterAll("a")
        assertEquals(mapOf("b" to 500), notes.unread())
        val adapter = java.io.File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText()
        assertTrue(adapter.contains("noteNotFetched(contactId, response) else runNotes?.readAfterAll(contactId)"))
    }
}
