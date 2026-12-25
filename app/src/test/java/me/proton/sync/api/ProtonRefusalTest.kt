package me.proton.sync.api

import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.account.SignInErrors
import me.proton.sync.calendar.DeletionPassRefusals
import me.proton.sync.calendar.EventDownloadFailures
import me.proton.sync.calendar.EventUploadRefusals
import me.proton.sync.contacts.ContactEditRefusals
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * What a failed answer of Proton is about, by its Code first and its status only where the Code says nothing (2.3.2,
 * B-045): a human verification (9001) is the account's whatever status it comes with; a refused app version (5003) ends a
 * run whose list met it, and refuses a single item like any other answer.
 */
class ProtonRefusalTest {

    private companion object {
        const val A = "refusals@example.test"
    }

    private fun body(code: Int) = """{"Code":$code,"Error":"Made-up text"}"""

    private val items = listOf<Pair<String, (Int, Int?) -> Boolean>>(
        "edit" to { status, code -> ContactEditRefusals.isRefusal(status, code) },
        "upload" to { status, code -> EventUploadRefusals.isRefusal(status, code) },
        // The third refusal of a deletion gives it up.
        "deletion" to { status, code -> DeletionPassRefusals.givesUp(status, 3, code) },
        "event" to { status, code ->
            EventDownloadFailures.classify(EventDownloadFailures.FailedGet("made-up", status, code, null), 0) == EventDownloadFailures.GetFailure.REFUSED
        },
    )

    @Test
    fun `a human verification never counts against an item, a refusal for the app's version does like any other`() {
        for ((what, refused) in items) for (status in listOf(400, 403, 409, 422)) {
            assertFalse("$what $status", refused(status, 9001))
            // Proton answers single calls with it too ("You need to update this app in order to perform this operation"): the
            // call that lists everything already fails where it means the whole app.
            assertTrue("$what $status", refused(status, 5003))
            assertTrue("$what $status", refused(status, 2001))
        }
        // A server error says nothing of the item, whatever its Code.
        for ((what, refused) in items) for (status in listOf(500, 503)) for (code in listOf(null, 2001, 5003, 9001)) {
            assertFalse("$what $status $code", refused(status, code))
        }
    }

    @Test
    fun `Code 9001 asks for a verification with any failed status but 401 and 429, which keep their own handling`() {
        for (status in listOf(400, 403, 422, 500)) assertEquals("$status", ProtonRefusal.HUMAN_VERIFICATION, ProtonRefusal.of(status, 9001))
        for (status in listOf(200, 401, 429)) assertNotEquals("$status", ProtonRefusal.HUMAN_VERIFICATION, ProtonRefusal.of(status, 9001))
    }

    @Test
    fun `without such a Code the status decides, as before`() {
        for (code in listOf(null, 2001, 10013)) {
            assertEquals(ProtonRefusal.SESSION, ProtonRefusal.of(401, code))
            for (status in listOf(408, 429, 500, 503)) assertEquals("$status", ProtonRefusal.PASSING, ProtonRefusal.of(status, code))
            for (status in listOf(400, 403, 404, 409, 422)) assertEquals("$status", ProtonRefusal.REQUEST, ProtonRefusal.of(status, code))
        }
        // One item's Code inside an answer that succeeded as a request is the item's.
        for (code in listOf(9001, 5003, 2001)) assertEquals("$code", ProtonRefusal.REQUEST, ProtonRefusal.of(200, code))
    }

    // ---- The interceptor ----------------------------------------------------------------------------------------------

    private var status = 400
    private var answer = ""
    private val warnings = mutableListOf<String>()
    private val client = OkHttpClient.Builder()
        .addInterceptor(AuthInterceptor(warn = { warnings += it }, sessionFor = { null }))
        .addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("made up")
                .body(answer.toResponseBody("application/json".toMediaType())).build()
        }
        .build()

    private fun call(path: String, account: String?): String = client.newCall(
        Request.Builder().url("https://mail-api.proton.me/$path").apply { if (account != null) tag(String::class.java, account) }.build()
    ).execute().use { it.body!!.string() }

    @Before
    @After
    fun forget() {
        HumanVerification.clear(A)
    }

    @Test
    fun `a 9001 with another status than 422 marks the account, an invite email's still does not`() {
        answer = body(9001)
        assertEquals("the body is left to its reader", answer, call("mail/v4/messages", A))
        assertFalse(HumanVerification.isRequired(A))
        call("contacts/v4/contacts", A)
        assertTrue(HumanVerification.isRequired(A))
        HumanVerification.clear(A)
        status = 401
        call("contacts/v4/contacts", A)
        assertFalse(HumanVerification.isRequired(A))
    }

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    @Test
    fun `the answer that ended a run names a refused app version, whatever its status, and nothing else does`() {
        for (status in listOf(400, 403, 422, 500)) for (retries in listOf(true, false)) {
            val reason = "Failed to fetch calendars: " + ProtonRefusal.reason(status, 5003)
            assertEquals(reason, R.string.error_app_version, SyncNotificationHelper.friendlyMessageRes(reason, retries))
        }
        assertEquals("HTTP 422", ProtonRefusal.reason(422, 2001))
        assertEquals("HTTP 503", ProtonRefusal.reason(503, null))
        // One item's refusal keeps its own text.
        assertEquals(R.string.error_request_rejected, SyncNotificationHelper.friendlyMessageRes("Could not update an event on Proton: HTTP 422 (Code 5003: x)", true))
        // Both lists a sync starts with carry it, and a 403 for the app's version is no expired session.
        assertTrue(source("calendar/CalendarSyncAdapter.kt").contains(
            "\"Failed to fetch calendars: \" + ProtonRefusal.reason(calendarsResponse.code(), ProtonApiError.parse(errorBody)?.first)"))
        val contacts = source("contacts/ContactsSyncAdapter.kt").substringAfter("private suspend fun fetchAllContacts(").substringBefore("\n    }\n")
        assertTrue(contacts.contains("if (code == 401 || code == 403 && ProtonRefusal.of(code, protonCode) == ProtonRefusal.REQUEST) {"))
        assertTrue(contacts.contains("\"Failed to fetch contacts from server: \" + ProtonRefusal.reason(code, protonCode)"))
    }

    @Test
    fun `a run failed for the app's version is a hard error, judged by its own reason and before a 403 in it`() {
        val post = source("SyncUtils.kt").substringAfter("internal fun savePostSyncResult(").substringBefore("\n    }\n")
        assertTrue(post.contains("failure?.contains(ProtonRefusal.APP_VERSION_REASON) == true"))
        val branch = post.substringAfter("} else if (versionRefused) {").substringBefore("} else if (err != null) {")
        assertTrue(branch.length < 700)
        val zeroed = branch.indexOf("if (forcedResync == null) syncResult.stats.numIoExceptions = 0")
        assertTrue(zeroed in 0 until branch.indexOf("syncResult.stats.numAuthExceptions++"))
        assertFalse(branch.contains("pauseSyncAfterAuthFailure") || branch.contains("notifyReLoginRequired"))
        val preflight = source("SyncUtils.kt").substringAfter("fun runSyncPreflight(").substringBefore("\n    }\n")
        assertTrue(preflight.contains("if (unanswered.reason.contains(ProtonRefusal.APP_VERSION_REASON)) syncResult.stats.numAuthExceptions++"))
    }

    @Test
    fun `the probe's app-version mode answers its account as Proton refuses a version`() {
        AuthInterceptor.debugAnswerVerificationRequiredFor = A
        AuthInterceptor.debugAnswerAppVersionRefused = true
        try {
            assertTrue(call("contacts/v4/contacts", A).contains("5003"))
            assertFalse(HumanVerification.isRequired(A))
        } finally {
            AuthInterceptor.debugAnswerVerificationRequiredFor = null
            AuthInterceptor.debugAnswerAppVersionRefused = false
        }
    }

    @Test
    fun `Proton's words are shown cleaned, and a sign-out link never`() {
        assertEquals("Account setup incomplete", ProtonApiError.text("""{"Code":2011,"Error":"<b>Account</b> setup\nincomplete"}"""))
        assertEquals("Ask <address>", ProtonApiError.text("""{"Code":2011,"Error":"Ask admin@example.test"}"""))
        assertNull(ProtonApiError.text("""{"Code":10406,"Error":"<a href=\"https://example.test/#token=made-up\">Manage</a>"}"""))
        assertNull(ProtonApiError.text("""{"Code":2011}"""))
        assertNull(ProtonApiError.text(null))
    }

    // ---- The refresh and the sign-in ----------------------------------------------------------------------------------

    @Test
    fun `a refresh refused for the app's version does not end the session`() {
        val outcome = TokenRefresher.outcomeOf(400, body(5003))
        assertTrue(outcome is TokenRefresher.Outcome.Failed)
        val text = SyncNotificationHelper.friendlyMessageRes((outcome as TokenRefresher.Outcome.Failed).reason, true)
        assertEquals(R.string.error_app_version, text)
        // The refresh token itself refused still does.
        assertTrue(TokenRefresher.outcomeOf(400, body(2001)) is TokenRefresher.Outcome.Refused)
        assertTrue(TokenRefresher.outcomeOf(422, body(10013)) is TokenRefresher.Outcome.Refused)
    }

    @Test
    fun `the sign-in does not ask to try again when Proton refuses the app's version`() {
        assertEquals(
            SignInErrors.Kind.APP_VERSION_REFUSED,
            SignInErrors.kindOf(SrpAuthHandler.AuthException("technical text", httpStatus = 400, protonCode = 5003)),
        )
    }
}
