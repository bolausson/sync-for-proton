package me.proton.sync.contacts

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import me.proton.sync.SyncPreferences
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.models.ContactCard
import me.proton.sync.api.models.ContactDetail
import me.proton.sync.api.models.ContactMeta
import me.proton.sync.crypto.ContactDecryptor
import me.proton.sync.crypto.KeyManager
import me.proton.sync.db.daos.ContactSyncDao
import me.proton.sync.db.entities.ContactSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Two helpers of the contacts sync, run as they are (2.3.2, B-055): where the header pass sends one contact of Proton's list
 * (ContactsSyncAdapter.routeHeader), and what comes of a fetched contact's cards (decodeFetchedCard). Made-up contacts only.
 */
class HeaderRouteTest {

    private val account = "user@example.test"
    private val prefs = FakePrefs()

    private fun <T> bare(type: Class<T>): T {
        val unsafe = Class.forName("sun.misc.Unsafe")
        val instance = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return type.cast(unsafe.getMethod("allocateInstance", Class::class.java).invoke(instance, type))!!
    }

    /** A Context for the default preferences alone. */
    private class Prefs : ContextWrapper(null) {
        lateinit var prefs: SharedPreferences
        override fun getSharedPreferences(name: String, mode: Int) = prefs
        override fun getPackageName() = "me.proton.sync"
        override fun getApplicationContext(): Context = this
    }

    private fun <T> unused(type: Class<T>): T = type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ -> throw AssertionError("${method.name} is not to be called") })!!

    private val adapter: ContactsSyncAdapter = AccountSessionManager(bare(android.accounts.AccountManager::class.java)).let { sessions ->
        val keys = KeyManager(sessions)
        ContactsSyncAdapter(
            bare(Prefs::class.java).also { it.prefs = prefs }, false, unused(ProtonApiClient::class.java), sessions, ContactDecryptor(keys), unused(ContactSyncDao::class.java), keys
        )
    }

    // ---- routeHeader ----

    /** Where contact "co" went. */
    private data class Went(
        val fetched: Boolean = false, val backfillOnly: Boolean = false, val notWritten: Boolean = false, val protonsVersion: Boolean = false, val uploadWaits: Boolean = false,
        val skipped: Int = 0, val conflicts: Int = 0, val asked: Boolean = false, val answered: Boolean = false, val regrouped: Int = 0, val ahead: Boolean? = null,
    )

    private fun meta(modifyTime: Long) = ContactMeta("co", "Made-up Person", "uid", 100, 1, modifyTime, emptyList())

    /** A contact synced at 1000 as raw contact 7, its structured name known. */
    private val synced = ContactSyncEntity(accountName = account, protonContactId = "co", androidRawContactId = 7, lastModified = 1000, serverHasN = 1, serverGiven = "Made-up", serverFamily = "Person")

    private fun route(
        existing: ContactSyncEntity?, listed: Long = 1000, edited: Boolean = false, hold: ContactDownloadHolds.Hold? = null, filterStale: Boolean = false, nameMode: Boolean = false,
        drifted: Boolean = false, waits: Boolean = false,
    ): Went {
        val toFetch = ArrayList<ContactMeta>()
        val backfillOnly = HashSet<String>()
        val rejudgeNoWrite = HashSet<String>()
        val useRemote = ArrayList<ContactMeta>()
        val active = if (waits) hashSetOf("co") else HashSet()
        val tally = ContactsSyncAdapter.HeaderTally()
        // Without an answer the prompt is posted last, by Android, which is not here.
        val unanswered = edited && listed > (existing?.lastModified ?: 0) && prefs.values["conflict_${account}_co"] == null
        val run = {
            adapter.routeHeader(
                account, bare(android.content.ContentProviderClient::class.java), meta(listed), existing, if (edited) setOf(7L) else emptySet(), listOfNotNull(hold).associateBy { it.protonId },
                filterStale, nameMode, drifted, toFetch, backfillOnly, rejudgeNoWrite, useRemote, active, tally
            )
        }
        if (unanswered) runCatching(run) else run()
        return Went(
            fetched = toFetch.isNotEmpty(), backfillOnly = "co" in backfillOnly, notWritten = "co" in rejudgeNoWrite, protonsVersion = useRemote.isNotEmpty(), uploadWaits = "co" in active,
            skipped = tally.skipped, conflicts = tally.conflicts, asked = "co" in tally.inConflict, answered = "co" in tally.answered, regrouped = tally.regrouped, ahead = tally.aheadOfProton["co"],
        )
    }

    @Test
    fun `a new contact and a changed one are fetched, an unchanged one is not`() {
        assertEquals(Went(fetched = true), route(null))
        assertEquals(Went(fetched = true), route(synced, listed = 1001))
        assertEquals(Went(skipped = 1), route(synced))
        // Its phone edit alone is no reason to fetch it: the upload carries it.
        assertEquals(Went(skipped = 1), route(synced, edited = true))
    }

    @Test
    fun `a contact the phone lost is fetched however old it is`() {
        assertEquals(Went(fetched = true), route(synced.copy(androidRawContactId = null)))
        assertEquals(Went(fetched = true), route(synced.copy(androidRawContactId = null, lastModified = 5000)))
    }

    @Test
    fun `a record without Proton's name is fetched for it, and not written`() {
        assertEquals(Went(fetched = true, backfillOnly = true), route(synced.copy(serverHasN = null)))
        assertEquals(Went(fetched = true, backfillOnly = true), route(synced.copy(serverGiven = null, serverFamily = null)))
        assertEquals("a contact without a structured name is known to have none", Went(skipped = 1), route(synced.copy(serverHasN = 0, serverGiven = null, serverFamily = null)))
        // Bookkeeping is no collision: an edited one is asked about nothing.
        assertEquals(Went(fetched = true, backfillOnly = true), route(synced.copy(serverHasN = null), edited = true))
    }

    @Test
    fun `one that is looked at again is fetched, and an unsent edit of it is not written over`() {
        assertEquals(Went(fetched = true), route(synced, filterStale = true))
        assertEquals(Went(fetched = true, notWritten = true), route(synced, filterStale = true, edited = true))
        assertEquals(Went(fetched = true, regrouped = 1), route(synced, drifted = true))
        assertEquals(Went(fetched = true, notWritten = true, regrouped = 1), route(synced, drifted = true, edited = true))
        // The mode for contacts without a structured name reaches no other.
        assertEquals(Went(skipped = 1), route(synced, nameMode = true))
        assertEquals(Went(fetched = true), route(synced.copy(serverHasN = 0), nameMode = true))
    }

    @Test
    fun `a record ahead of Proton's time is looked at again, but not while an edit waits`() {
        val ahead = synced.copy(lastModified = 1000 + ContactDateRewrite.CURRENT_SLACK_S + 1)
        assertEquals(Went(fetched = true, ahead = true), route(ahead))
        assertEquals("fetched for its groups anyway", Went(fetched = true, regrouped = 1, ahead = false), route(ahead, drifted = true))
        assertEquals(Went(skipped = 1), route(ahead, edited = true))
        assertEquals("the answer's way back", Went(skipped = 1), route(synced.copy(lastModified = 1000 + ContactDateRewrite.CURRENT_SLACK_S)))
    }

    @Test
    fun `a contact changed on both sides goes by the user's answer, and without one waits for it`() {
        val key = "conflict_${account}_co"
        val waiting = Went(uploadWaits = true, conflicts = 1, asked = true)
        assertEquals(waiting, route(synced, listed = 2000, edited = true, waits = true))

        prefs.values[key] = ConflictResolutionReceiver.keepMine(2000)
        assertEquals("the upload may go", Went(answered = true), route(synced, listed = 2000, edited = true, waits = true))
        assertEquals("until Proton took it the answer stands", ConflictResolutionReceiver.keepMine(2000), prefs.values[key])

        prefs.values[key] = ConflictResolutionReceiver.useProtons(null)
        assertEquals(Went(protonsVersion = true, uploadWaits = true), route(synced, listed = 2000, edited = true, waits = true))
        assertNull("used up", prefs.values[key])

        prefs.values[key] = ConflictResolutionReceiver.DECISION_SKIP
        assertEquals(waiting, route(synced, listed = 2000, edited = true, waits = true))
        assertEquals(ConflictResolutionReceiver.DECISION_SKIP, prefs.values[key])
    }

    @Test
    fun `a Keep mine about an older version of Proton's is asked again`() {
        val key = "conflict_${account}_co"
        prefs.values[key] = ConflictResolutionReceiver.keepMine(1500)
        // The prompt is Android's to post; that it is asked is decided before.
        runCatching { route(synced, listed = 2000, edited = true, waits = true) }
        assertNull(prefs.values[key])
    }

    @Test
    fun `a contact too large for the phone waits at that version, and its hold ends with it`() {
        val hold = ContactDownloadHolds.Hold("co", 2000, onPhone = true)
        assertEquals(Went(skipped = 1, uploadWaits = true), route(synced, listed = 2000, hold = hold))
        assertEquals("another version is another try", Went(fetched = true), route(synced, listed = 2001, hold = hold))
        val new = ContactDownloadHolds.Hold("co", 2000, onPhone = false)
        assertEquals(Went(skipped = 1), route(null, listed = 2000, hold = new))
        assertEquals("the situation is another", Went(fetched = true), route(synced, listed = 2000, hold = new))

        val stored = SyncPreferences.contactDownloadTooLargeKey(account)
        prefs.values[stored] = ContactDownloadHolds.format(listOf(ContactDownloadHolds.Hold("co", 900, true), ContactDownloadHolds.Hold("other", 900, true)))
        assertEquals(Went(skipped = 1), route(synced, hold = ContactDownloadHolds.Hold("co", 900, true)))
        assertEquals("only the other's is left", setOf("other"), ContactDownloadHolds.all(prefs, account).keys)
    }

    // ---- decodeFetchedCard ----

    private fun card(type: Int, text: String) = ContactCard(type = type, data = text, signature = null)

    private fun decoded(vararg cards: ContactCard) = adapter.decodeFetchedCard(account, ContactDetail("co", "Made-up Person", "uid", 100, 1, 1000, cards.toList(), null))

    @Test
    fun `a contact's cards come back as one, with what was read of them`() {
        val both = decoded(
            card(ContactCard.TYPE_CLEARTEXT, "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Made-up Person\r\nUID:uid\r\nEND:VCARD"),
            card(ContactCard.TYPE_CLEARTEXT, "BEGIN:VCARD\r\nVERSION:4.0\r\nTEL:+12025550100\r\nNOTE:Made-up note\r\nEND:VCARD"),
        )!!
        assertEquals("Made-up Person", both.vCard.formattedName.value)
        assertEquals(listOf("+12025550100"), both.vCard.telephoneNumbers.map { it.text })
        assertEquals("Made-up note", both.vCard.notes.single().value)
        assertTrue(both.read.vCard, both.read.vCard.contains("TEL:+12025550100") && both.read.vCard.contains("FN:Made-up Person"))
    }

    @Test
    fun `a contact that does not decrypt is no empty contact`() {
        // Thrown, so that applyFetchedContact counts it as failed and keeps its record as it was.
        assertThrows(Exception::class.java) {
            decoded(
                card(ContactCard.TYPE_CLEARTEXT, "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Made-up Person\r\nEND:VCARD"),
                card(ContactCard.TYPE_ENCRYPTED, "-----BEGIN PGP MESSAGE-----\n\nbWFkZSB1cA==\n-----END PGP MESSAGE-----"),
            )
        }
    }
}
