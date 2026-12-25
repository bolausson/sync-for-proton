package me.proton.sync.api

import kotlinx.coroutines.runBlocking
import me.proton.sync.SyncPreferences
import me.proton.sync.account.AccountSession
import me.proton.sync.api.models.CalendarEventSyncData
import me.proton.sync.api.models.CalendarEventSyncOperation
import me.proton.sync.api.models.CalendarEventSyncRequest
import me.proton.sync.api.models.ContactCard
import me.proton.sync.api.models.CreateContactBody
import me.proton.sync.api.models.CreateContactRequest
import me.proton.sync.api.models.DeleteContactsRequest
import me.proton.sync.api.models.UpdateContactRequest
import me.proton.sync.calendar.DeleteOpVerdict
import me.proton.sync.calendar.EventDeletionFailures
import me.proton.sync.calendar.EventUploadRefusals
import me.proton.sync.calendar.SyncOpResult
import me.proton.sync.calendar.deleteOpVerdict
import me.proton.sync.calendar.firstSyncOpResult
import me.proton.sync.calendar.hasErrorCode
import me.proton.sync.contacts.ContactDeletionFailures
import me.proton.sync.contacts.ContactEditRefusals
import me.proton.sync.contacts.ContactUploadRefusals
import me.proton.sync.contacts.FakePrefs
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The debug build's refusal fixture (B-030, 2.2.10; RefusalFixture): Proton's answer to the upload or the deletion of
 * one event or contact, made a refusal on the phone without the network, so the 2.2.0 strikes, lasting notices and
 * give-ups can be checked on a phone. Runs the real [ProtonApiClient] through real Retrofit and OkHttp with the real
 * [AuthInterceptor], and reads each canned answer with the app's own readers; only the sessions and Proton (the wire,
 * which records what would have gone out) are stood in. Made-up accounts and ids only.
 */
class RefusalFixtureTest {

    private companion object {
        const val A = "refusal-a@example.test"
        const val B = "refusal-b@example.test"
        const val CAL = "Y2FsZW5kYXItYQ=="
        /** Made-up ids in Proton's shapes: base64 with padding, '+' and '/'. */
        const val EVENT = "bWFkZS11cC+ldmVudC/h=="
        const val OTHER_EVENT = "bWFkZS11cC1ldmVudC1i=="
        const val CONTACT = "bWFkZS11cC1jb250YWN0+/=="
        const val OTHER_CONTACT = "bWFkZS11cC1jb250YWN0LWI="
    }

    private val sessions = mapOf(
        A to AccountSession(A, accessToken = "token-a", refreshToken = "refresh-a", uid = "uid-a"),
        B to AccountSession(B, accessToken = "token-b", refreshToken = "refresh-b", uid = "uid-b"),
    )
    private val sent = CopyOnWriteArrayList<Request>()
    private val warnings = CopyOnWriteArrayList<String>()
    private val prefs = FakePrefs()

    /** Proton, standing in: records the request and takes it (Code 1000). */
    private val wire = Interceptor { chain ->
        sent += chain.request()
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("""{"Code":1000}""".toResponseBody("application/json".toMediaType()))
            .build()
    }

    private val api: ProtonApiClient = Retrofit.Builder()
        .baseUrl("https://mail-api.proton.me/")
        .client(
            OkHttpClient.Builder()
                .addInterceptor(AuthInterceptor(warn = { warnings += it }, sessionFor = { sessions[it] }))
                .addInterceptor(wire)
                .build()
        )
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(ProtonApiClient::class.java)

    @Before
    @After
    fun reset() {
        RefusalFixture.disarm(prefs, A)
        RefusalFixture.disarm(prefs, B)
        sent.clear()
        warnings.clear()
    }

    private fun arm(kind: RefusalFixture.Kind, id: String, mode: RefusalFixture.Mode, account: String = A) =
        RefusalFixture.arm(prefs, account, RefusalFixture.Target(kind, id, mode))

    private fun delete(id: String, account: String = A) = runBlocking {
        api.syncCalendarEvents(account, CAL, CalendarEventSyncRequest("member", listOf(CalendarEventSyncOperation(id = id, deletionReason = 0))))
    }

    private fun update(id: String?) = runBlocking {
        api.syncCalendarEvents(A, CAL, CalendarEventSyncRequest("member", listOf(
            CalendarEventSyncOperation(id = id, event = CalendarEventSyncData(sharedKeyPacket = "a2V5"), overwrite = if (id == null) 0 else null)
        )))
    }

    private val card = ContactCard(type = 0, data = "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Sync fixture\r\nEND:VCARD", signature = null)

    // ---- Events -----------------------------------------------------------------------------------------------------

    @Test
    fun `refuse answers the event's deletion and update with HTTP 422, and nothing reaches Proton`() {
        arm(RefusalFixture.Kind.EVENT, EVENT, RefusalFixture.Mode.REFUSE)
        val deletion = delete(EVENT)
        assertEquals(422, deletion.code())
        val body = deletion.errorBody()!!.string()
        assertEquals(2001, protonErrorCode(body))
        assertTrue(body, body.contains(RefusalFixture.REFUSED_TEXT))
        // A refusal of the deletion itself: the strikes of EventDeletionFailures and DeletionPassRefusals count it.
        assertTrue(EventDeletionFailures.isRefusal(deletion.code()))
        assertFalse(hasErrorCode(body, 2011) || hasErrorCode(body, 2026))
        val updated = update(EVENT)
        assertEquals(422, updated.code())
        // The update's refusal: not the read-only give-up, so it counts a strike of the upload (EventUploadRefusals, 2.2.10).
        val updatedBody = updated.errorBody()!!.string()
        assertFalse(hasErrorCode(updatedBody, 2011) || hasErrorCode(updatedBody, 2026))
        assertTrue(EventUploadRefusals.isRefusal(updated.code(), protonErrorCode(updatedBody)))
        assertTrue(sent.isEmpty())
        // Logged with what it answered, by id.
        assertEquals(
            listOf(
                "refusal-fixture answered the deletion of event $EVENT of $A: HTTP 422 (refuse)",
                "refusal-fixture answered the update of event $EVENT of $A: HTTP 422 (refuse)",
            ),
            warnings.toList()
        )
    }

    @Test
    fun `reject answers with Proton's 200 whose operation is rejected, as the upload and the pass read it`() {
        arm(RefusalFixture.Kind.EVENT, EVENT, RefusalFixture.Mode.REJECT)
        val deletion = delete(EVENT)
        assertTrue(deletion.isSuccessful)
        val op = firstSyncOpResult(deletion.body())
        assertEquals(SyncOpResult(2001, RefusalFixture.REJECTED_TEXT), op)
        // The settle paths' verdict: rejected, retried until its third (settleDeleteResponse, the pass's REJECTED branch).
        assertEquals(DeleteOpVerdict.REJECTED, deleteOpVerdict(op.code, op.error))
        assertEquals(SyncOpResult(2001, RefusalFixture.REJECTED_TEXT), firstSyncOpResult(update(EVENT).body()))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `readonly answers with the read-only calendar's 400 and Code 2011, given up at once`() {
        arm(RefusalFixture.Kind.EVENT, EVENT, RefusalFixture.Mode.READ_ONLY)
        val deletion = delete(EVENT)
        assertEquals(400, deletion.code())
        val body = deletion.errorBody()!!.string()
        assertTrue(body, hasErrorCode(body, 2011))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `only the target's uploads and deletions are answered, of its account, never a read`() {
        arm(RefusalFixture.Kind.EVENT, EVENT, RefusalFixture.Mode.REFUSE)
        assertEquals(200, delete(OTHER_EVENT).code())
        assertEquals(200, delete(EVENT, account = B).code())
        assertEquals(200, update(OTHER_EVENT).code())
        // A new event is not this one.
        assertEquals(200, update(null).code())
        // A read of the event goes to Proton.
        runBlocking { api.getCalendarEvent(A, CAL, EVENT) }
        assertEquals(5, sent.size)
        assertTrue(warnings.isEmpty())
        // Nothing armed: everything goes.
        RefusalFixture.disarm(prefs, A)
        assertEquals(200, delete(EVENT).code())
        assertEquals(6, sent.size)
    }

    @Test
    fun `new answers every event the account creates, and no update or deletion`() {
        arm(RefusalFixture.Kind.EVENT, RefusalFixture.NEW, RefusalFixture.Mode.REJECT)
        val created = update(null)
        assertEquals(SyncOpResult(2001, RefusalFixture.REJECTED_TEXT), firstSyncOpResult(created.body()))
        assertTrue(sent.isEmpty())
        assertEquals(listOf("refusal-fixture answered the creation of a new event of $A: HTTP 200 (reject)"), warnings.toList())
        assertEquals(200, delete(EVENT).code())
        assertEquals(200, update(EVENT).code())
        assertEquals(2, sent.size)
    }

    @Test
    fun `lost lets the event's update and deletion reach Proton, and loses the answers`() {
        arm(RefusalFixture.Kind.EVENT, EVENT, RefusalFixture.Mode.LOST)
        // As a connection cut right then: for the app a read timeout, one the next sync retries (ContactUploadRefusals).
        for (call in listOf<() -> Any>({ update(EVENT) }, { delete(EVENT) })) {
            val lost = org.junit.Assert.assertThrows(java.net.SocketTimeoutException::class.java) { call() }
            assertTrue(me.proton.sync.contacts.ContactUploadRefusals.isPassingThrow(lost))
        }
        assertEquals("Proton has both", 2, sent.size)
        assertEquals(
            listOf(
                "refusal-fixture lost Proton's answer to the update of event $EVENT of $A: HTTP 200 (lost)",
                "refusal-fixture lost Proton's answer to the deletion of event $EVENT of $A: HTTP 200 (lost)",
            ),
            warnings.toList()
        )
        // Every other request's answer arrives, the event's own read among them.
        assertEquals(200, update(OTHER_EVENT).code())
        runBlocking { api.getCalendarEvent(A, CAL, EVENT) }
        assertEquals(2, warnings.size)
        // A contact's too, and it is kept over a restart like any other mode.
        assertTrue(RefusalFixture.applies(RefusalFixture.Kind.CONTACT, RefusalFixture.Mode.LOST))
        assertEquals("event:lost:$EVENT", prefs.getString(SyncPreferences.debugRefusalFixtureKey(A), null))
    }

    // ---- Contacts ---------------------------------------------------------------------------------------------------

    @Test
    fun `a contact's deletion is refused with 422, or rejected for that contact inside Proton's 200`() {
        arm(RefusalFixture.Kind.CONTACT, CONTACT, RefusalFixture.Mode.REFUSE)
        val refused = runBlocking { api.deleteContacts(A, DeleteContactsRequest(ids = listOf(CONTACT))) }
        assertEquals(422, refused.code())
        assertTrue(ContactDeletionFailures.isRefusal(refused.code()))
        assertEquals(2001, protonErrorCode(refused.errorBody()!!.string()))
        // Its update too, in both modes: Proton answers a single update with an HTTP status, never a 200 with a verdict.
        val updated = runBlocking { api.updateContact(A, CONTACT, UpdateContactRequest(cards = listOf(card))) }
        assertEquals(422, updated.code())
        assertFalse(ContactUploadRefusals.isTransient(updated.code(), null))
        // A refusal of the edit itself, which counts a strike (ContactEditRefusals, 2.2.10).
        assertTrue(ContactEditRefusals.isRefusal(updated.code(), protonErrorCode(updated.errorBody()!!.string())))
        arm(RefusalFixture.Kind.CONTACT, CONTACT, RefusalFixture.Mode.REJECT)
        assertEquals(422, runBlocking { api.updateContact(A, CONTACT, UpdateContactRequest(cards = listOf(card))) }.code())
        val rejected = runBlocking { api.deleteContacts(A, DeleteContactsRequest(ids = listOf(CONTACT))) }
        assertTrue(rejected.isSuccessful)
        // Proton's batch shape, as its web client reads it (allSucceded): the global 1001, the contact's own 2001.
        val body = rejected.body()!!
        assertEquals(1001.0, body["Code"])
        val entry = (body["Responses"] as List<*>).single() as Map<*, *>
        assertEquals(CONTACT, entry["ID"])
        assertEquals(2001.0, (entry["Response"] as Map<*, *>)["Code"])
        assertTrue(sent.isEmpty())
        // Another contact, a deletion of two, a read: Proton's.
        runBlocking {
            api.deleteContacts(A, DeleteContactsRequest(ids = listOf(OTHER_CONTACT)))
            api.deleteContacts(A, DeleteContactsRequest(ids = listOf(CONTACT, OTHER_CONTACT)))
            api.updateContact(A, OTHER_CONTACT, UpdateContactRequest(cards = listOf(card)))
            api.getContact(A, CONTACT)
        }
        assertEquals(4, sent.size)
    }

    @Test
    fun `new contacts are refused, or each rejected inside the create batch's answer`() {
        arm(RefusalFixture.Kind.CONTACT, RefusalFixture.NEW, RefusalFixture.Mode.REJECT)
        val three = CreateContactRequest(contacts = List(3) { CreateContactBody(cards = listOf(card)) })
        val rejected = runBlocking { api.createContacts(A, three) }
        assertTrue(rejected.isSuccessful)
        // One verdict per contact, by Index, as flushBatchCreate reads them: each a refusal.
        val responses = rejected.body()!!["Responses"] as List<*>
        assertEquals(listOf(0.0, 1.0, 2.0), responses.map { (it as Map<*, *>)["Index"] })
        assertTrue(responses.all { ((it as Map<*, *>)["Response"] as Map<*, *>)["Code"] == 2001.0 })
        arm(RefusalFixture.Kind.CONTACT, RefusalFixture.NEW, RefusalFixture.Mode.REFUSE)
        assertEquals(422, runBlocking { api.createContacts(A, three) }.code())
        // An existing contact's deletion is not new.
        assertEquals(200, runBlocking { api.deleteContacts(A, DeleteContactsRequest(ids = listOf(CONTACT))) }.code())
        assertEquals(1, sent.size)
    }

    // ---- Armed, kept, ended -----------------------------------------------------------------------------------------

    @Test
    fun `the target is kept in the preferences until off, and restored at a debug build's start`() {
        arm(RefusalFixture.Kind.EVENT, EVENT, RefusalFixture.Mode.REJECT)
        assertEquals("event:reject:$EVENT", prefs.getString(SyncPreferences.debugRefusalFixtureKey(A), null))
        assertTrue("debug_refusal_fixture_" in SyncPreferences.ACCOUNT_SCOPED_PREFIXES)
        // A new process: restored from what was kept, every account's.
        val kept = FakePrefs()
        kept.edit().putString(SyncPreferences.debugRefusalFixtureKey(B), "contact:refuse:$CONTACT")
            .putString(SyncPreferences.debugRefusalFixtureKey("broken@example.test"), "contact:readonly:$CONTACT")
            .putString("unrelated", "event:refuse:$EVENT").apply()
        assertEquals(1, RefusalFixture.restore(kept))
        assertNull(RefusalFixture.targetOf(A))
        assertEquals(RefusalFixture.Target(RefusalFixture.Kind.CONTACT, CONTACT, RefusalFixture.Mode.REFUSE), RefusalFixture.targetOf(B))
        assertEquals(RefusalFixture.Target(RefusalFixture.Kind.CONTACT, CONTACT, RefusalFixture.Mode.REFUSE), RefusalFixture.disarm(kept, B))
        assertNull(kept.getString(SyncPreferences.debugRefusalFixtureKey(B), null))
        assertNull(RefusalFixture.targetOf(B))
    }

    @Test
    fun `only a usable target is read back`() {
        for (target in listOf(
            RefusalFixture.Target(RefusalFixture.Kind.EVENT, EVENT, RefusalFixture.Mode.READ_ONLY),
            RefusalFixture.Target(RefusalFixture.Kind.CONTACT, RefusalFixture.NEW, RefusalFixture.Mode.REJECT),
        )) {
            assertEquals(target, RefusalFixture.decode(RefusalFixture.encode(target)))
        }
        for (raw in listOf(null, "", "event", "event:refuse", "event:refuse:", "meeting:refuse:$EVENT", "event:deny:$EVENT",
            "contact:readonly:$CONTACT", "event:refuse:short", "event:refuse:has space in it", "event:refuse:a\"quote\"x")) {
            assertNull(raw, RefusalFixture.decode(raw))
        }
        assertTrue(RefusalFixture.validId(RefusalFixture.NEW))
        assertTrue(RefusalFixture.validId("abc-_DEF012345"))
        assertFalse(RefusalFixture.applies(RefusalFixture.Kind.CONTACT, RefusalFixture.Mode.READ_ONLY))
        assertTrue(RefusalFixture.applies(RefusalFixture.Kind.EVENT, RefusalFixture.Mode.READ_ONLY))
    }

    // ---- Only a debug build arms it -------------------------------------------------------------------------------------

    private fun source(path: String) = File("src/$path").readText().replace("\r\n", "\n")

    @Test
    fun `only the debug verb and a debug build's start arm it, and the interceptor asks it before the network`() {
        val kotlin = File("src").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
        val arming = kotlin.filter { f -> f.readText().let { it.contains("RefusalFixture.arm(") || it.contains("RefusalFixture.restore(") } }
            .map { it.name }.toSet()
        assertEquals(setOf("RefusalFixtureDebug.kt", "ProtonSyncApp.kt"), arming.filterNot { it.endsWith("Test.kt") }.toSet())
        val app = source("main/java/me/proton/sync/ProtonSyncApp.kt")
        val debugOnly = app.substringAfter("        if (BuildConfig.DEBUG) {\n").substringBefore("\n        }\n")
        assertTrue(debugOnly, debugOnly.contains("me.proton.sync.api.RefusalFixture.restore("))
        assertEquals(1, Regex("RefusalFixture\\.restore\\(").findAll(app).count())
        val activity = source("main/java/me/proton/sync/settings/SyncSettingsActivity.kt")
        assertTrue(activity.contains("if (!me.proton.sync.BuildConfig.DEBUG || intent == null) return"))
        assertTrue(activity.contains(
            "\"refusal_fixture\" -> RefusalFixtureDebug.run(applicationContext, syncDatabase, account, intent, lifecycleScope)"
        ))
        val interceptor = source("main/java/me/proton/sync/api/AuthInterceptor.kt")
        val chain = interceptor.indexOf("?: debugRefusal(originalRequest, isAuthEndpoint, accountName, signInOwner)")
        assertTrue(chain in interceptor.indexOf("var response = debugSignIn(") until interceptor.indexOf("?: chain.proceed(requestBuilder.build())"))
    }

    @Test
    fun `the script's new verbs send the commands the debug entry point knows`() {
        // The debug script is not part of the public source, whose build check runs these tests from app/ alone.
        val file = File("../tools/debug/sync-debug.sh")
        Assume.assumeTrue("no debug script in this source tree", file.exists())
        val script = file.readText()
        val activity = source("main/java/me/proton/sync/settings/SyncSettingsActivity.kt")
        for ((verb, command) in listOf(
            "refusal-fixture" to "refusal_fixture", "bulk-deletion" to "bulk_deletion", "event-vanish" to "event_vanish",
        )) {
            assertTrue(verb, script.contains("\n  $verb)\n"))
            // Every mode the fixture knows gets through the script, a lost answer's too (round 11).
            if (verb == "refusal-fixture") {
                assertTrue(script.contains("case \"\$mode\" in refuse|reject|lost) ;; readonly) [ \"\$3\" = event ] || usage ;; *) usage ;; esac"))
                assertEquals(setOf("refuse", "reject", "lost", "readonly"), RefusalFixture.Mode.entries.map { it.word }.toSet())
            }
            assertTrue(verb, script.contains("--es debug_command $command "))
            assertTrue(command, activity.contains("\"$command\" -> "))
        }
    }

    @Test
    fun `every verb that sends its own command ends the script there, with success`() {
        // Review finding R2-CNP-6 of the round-2 merge: the refusal-fixture arm had no exit 0, so after sending its command
        // the script fell through to the second case block, printed the usage text and exited 2, and a caller that reads
        // the status took a sent command for a failure (and could arm a refusal twice).
        val file = File("../tools/debug/sync-debug.sh")
        Assume.assumeTrue("no debug script in this source tree", file.exists())
        val script = file.readText().replace("\r\n", "\n")
        val start = script.indexOf("\ncase \"\$1\" in\n")
        assertTrue(start >= 0)
        val block = script.substring(start, script.indexOf("\nesac\n", start))
        val arms = Regex("\n  ([A-Za-z0-9|_-]+)\\)\n").findAll(block).toList()
        assertTrue("${arms.size} verbs", arms.size > 50)
        assertTrue(arms.any { it.groupValues[1] == "refusal-fixture" })
        for ((i, arm) in arms.withIndex()) {
            val body = block.substring(arm.range.last + 1, if (i + 1 < arms.size) arms[i + 1].range.first else block.length)
            if ("am start" !in body) continue
            val last = body.trimEnd().lines().takeLast(2).map { it.trim() }
            assertEquals(arm.groupValues[1], listOf("exit 0", ";;"), last)
        }
    }
}
