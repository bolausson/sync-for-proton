package me.proton.sync.api

import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.account.AccountSession
import me.proton.sync.backup.BackupSettings
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Proton's human verification (Code 9001) on requests other than the sign-in (2.2.4), each answered once (2.2.5).
 *
 * A customer's sign-in ended right after its CAPTCHA was solved: Proton asked again on the user information call,
 * and the solved token went with POST auth/v4 only. Every sync of the account had already failed the same way, shown
 * as a generic error. Runs the real [AuthInterceptor] through real OkHttp; only the sessions and Proton are stood in.
 */
class HumanVerificationTest {

    private val sessions = mapOf(
        A to AccountSession(A, accessToken = "token-a", refreshToken = "refresh-a", uid = "uid-a"),
        B to AccountSession(B, accessToken = "token-b", refreshToken = "refresh-b", uid = "uid-b"),
    )
    private val sent = CopyOnWriteArrayList<Request>()
    private val warnings = CopyOnWriteArrayList<String>()

    /** Path endings the stand-in Proton answers with 422 Code 9001; every other call gets 200 Code 1000. */
    private var verifyPaths = emptySet<String>()

    private val proton = Interceptor { chain ->
        val request = chain.request()
        sent += request
        val ask = verifyPaths.any { request.url.encodedPath.endsWith(it) }
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(if (ask) 422 else 200)
            .message(if (ask) "Unprocessable Entity" else "OK")
            .body((if (ask) VERIFY else OK).toResponseBody(JSON))
            .build()
    }

    private val client = OkHttpClient.Builder()
        .addInterceptor(AuthInterceptor(warn = { warnings += it }, sessionFor = { sessions[it] }))
        .addInterceptor(proton)
        .build()

    @Before
    @After
    fun reset() {
        HumanVerification.clearPendings()
        for (account in listOf(A, B)) HumanVerification.clear(account)
        AuthInterceptor.debugAnswerVerificationRequiredFor = null
        AuthInterceptor.debugSignInScript = null
    }

    private fun request(path: String, account: String?, method: String = "GET"): Request =
        Request.Builder().url(BASE + path)
            .apply { if (account != null) protonAccountName(account) }
            .apply {
                when (method) {
                    "GET" -> get()
                    "DELETE" -> delete()
                    else -> this.method(method, "{}".toRequestBody(JSON))
                }
            }
            .build()

    private fun call(request: Request): Int = client.newCall(request).execute().use { it.code }

    private fun token(request: Request) = request.header("x-pm-human-verification-token")

    private fun type(request: Request) = request.header("x-pm-human-verification-token-type")

    @Test
    fun aSolvedTokenGoesWithTheUserInformationCallItAnswersAndNoOther() {
        HumanVerification.addPending(HumanVerification.solved("solved-1", "captcha", USER_INFO, A))
        call(request("users", B)) // another account's user information
        call(request("core/v4/keys/salts", A)) // the same account, another call
        call(request("users", A)) // the call that asked
        call(request("users", A)) // and only once
        assertEquals(listOf(null, null, "solved-1", null), sent.map { token(it) })
        assertEquals("captcha", type(sent[2]))
        assertEquals(0, HumanVerification.waitingCount())
    }

    @Test
    fun theSignInTokenGoesWithThePostToAuthV4AndNeitherItsInfoStepNorASignOut() {
        HumanVerification.addPending(HumanVerification.solved("solved-2", "captcha", SIGN_IN, accountName = null))
        call(request("users", A))
        call(request("auth/v4/info", null, method = "POST")) // the step before: another path
        call(request("auth/v4", A, method = "DELETE")) // a sign-out: the same path, another method
        call(request("auth/v4", null, method = "POST"))
        assertEquals(listOf(null, null, null, "solved-2"), sent.map { token(it) })
    }

    @Test
    fun anAnswerGoesWithTheRequestThatAskedOnlyNeverWithTheSignInsNextCalls() {
        // 2.2.4 sent a sign-in's solved CAPTCHA token again with its user information read. Proton's own clients never
        // send a solved token twice: a 9001 on the next call gets its own verification.
        HumanVerification.addPending(HumanVerification.solved("solved-4", "captcha", SIGN_IN, accountName = null))
        call(request("auth/v4", null, method = "POST"))
        call(request("users", A))
        HumanVerification.addPending(HumanVerification.solved("solved-5", "captcha", INFO, accountName = null))
        call(request("auth/v4/info", null, method = "POST"))
        call(request("auth/v4", null, method = "POST"))
        HumanVerification.addPending(HumanVerification.solved("solved-6", "captcha", TWO_FACTOR, A))
        call(request("auth/v4/2fa", A, method = "POST"))
        call(request("users", A))
        assertEquals(listOf("solved-4", null, "solved-5", null, "solved-6", null), sent.map { token(it) })
    }

    @Test
    fun answersForTheInfoStepAndTheSignInWaitSideBySide() {
        // A retry runs the whole sign-in step again (info, then sign-in). Proton asked on the sign-in, then on the info
        // step of the retry: each answer waits for its own request, and the next retry sends both, one each.
        HumanVerification.addPending(HumanVerification.solved("for-sign-in", "captcha", SIGN_IN, accountName = null))
        HumanVerification.addPending(HumanVerification.solved("for-info", "email", INFO, accountName = null))
        assertEquals(2, HumanVerification.waitingCount())
        call(request("auth/v4/info", null, method = "POST"))
        call(request("auth/v4", null, method = "POST"))
        assertEquals(listOf("for-info", "for-sign-in"), sent.map { token(it) })
        assertEquals(listOf("email", "captcha"), sent.map { type(it) })
        assertEquals(0, HumanVerification.waitingCount())
    }

    @Test
    fun aSignInAnswerGoesWithItsOwnScreensSignInOnly() {
        // Two sign-in screens at once (Android's Settings and the launcher): a sign-in call has no account yet, so the
        // screen's tag tells them apart (HumanVerification.SignInOwner, a Retrofit tag of its own type).
        val screenA = HumanVerification.SignInOwner()
        val screenC = HumanVerification.SignInOwner()
        HumanVerification.addPending(HumanVerification.solved("for-a", "captcha", SIGN_IN, null, owner = screenA))
        HumanVerification.addPending(HumanVerification.solved("for-c", "captcha", SIGN_IN, null, owner = screenC))
        assertEquals("both wait: another screen's answer does not replace this one's", 2, HumanVerification.waitingCount())
        call(signIn(screenC))
        call(request("auth/v4", null, method = "POST")) // a probe, with no screen: takes neither
        call(signIn(screenA))
        assertEquals(listOf("for-c", null, "for-a"), sent.map { token(it) })
    }

    private fun signIn(owner: HumanVerification.SignInOwner) = request("auth/v4", null, method = "POST").newBuilder()
        .tag(HumanVerification.SignInOwner::class.java, owner).build()

    /** [request] as a sign-in screen's own call, carrying its tag. */
    private fun ofScreen(request: Request, owner: HumanVerification.SignInOwner) =
        request.newBuilder().tag(HumanVerification.SignInOwner::class.java, owner).build()

    @Test
    fun anAnswerForAStepAfterThePasswordGoesWithThatScreensCallNeverASyncsOfTheSameAccount() {
        // A sync of the account reads its addresses too. The answer to the sign-in's own GET addresses (or user
        // information) is the screen's (2.2.5): bound to the account name only, a sync's read could take it first.
        val screen = HumanVerification.SignInOwner()
        screen.hold(AccountSession(A, accessToken = "attempt", refreshToken = "attempt-refresh", uid = "attempt-uid"))
        HumanVerification.addPending(HumanVerification.solved("for-screen", "captcha", USER_INFO, A, owner = screen))
        call(request("users", A)) // the account's own read, untagged
        call(ofScreen(request("users", A), screen))
        assertEquals(listOf(null, "for-screen"), sent.map { token(it) })
        assertEquals(listOf("Bearer token-a", "Bearer attempt"), sent.map { it.header("Authorization") })
    }

    @Test
    fun aVerificationProtonAsksForOnASignInsOwnCallNeverMarksTheAccount() {
        // Its screen answers it: the tag says whose call it was.
        val screen = HumanVerification.SignInOwner()
        screen.hold(AccountSession(A, accessToken = "attempt", refreshToken = "attempt-refresh", uid = "attempt-uid"))
        verifyPaths = setOf("users")
        call(ofScreen(request("users", A), screen))
        assertFalse(HumanVerification.isRequired(A))
        assertTrue(warnings.isEmpty())
        call(request("users", A)) // the account's own call: marks, as before
        assertTrue(HumanVerification.isRequired(A))
    }

    @Test
    fun theSessionOfACallIsTheScreensAttemptForASignInsCallAndTheAccountsOtherwise() {
        val screen = HumanVerification.SignInOwner()
        val lookup = { name: String -> sessions[name] }
        assertEquals("token-a", HumanVerification.sessionOf(null, A, lookup)!!.accessToken)
        assertNull("a sign-in's call never takes the account's session", HumanVerification.sessionOf(screen, A, lookup))
        screen.hold(AccountSession(A, accessToken = "attempt", refreshToken = "attempt-refresh", uid = "attempt-uid"))
        assertEquals("attempt", HumanVerification.sessionOf(screen, A, lookup)!!.accessToken)
        assertEquals("token-a", HumanVerification.sessionOf(null, A, lookup)!!.accessToken)
        assertNull(HumanVerification.sessionOf(null, null, lookup))
        screen.release()
        assertNull(HumanVerification.sessionOf(screen, A, lookup))
    }

    @Test
    fun aNewerAnswerForTheSameRequestReplacesTheOlder() {
        HumanVerification.addPending(HumanVerification.solved("older", "captcha", USER_INFO, A))
        HumanVerification.addPending(HumanVerification.solved("newer", "sms", USER_INFO, A))
        HumanVerification.addPending(HumanVerification.solved("other-account", "captcha", USER_INFO, B))
        assertEquals(2, HumanVerification.waitingCount())
        call(request("users", A))
        call(request("users", A))
        assertEquals(listOf("newer", null), sent.map { token(it) })
        assertEquals("sms", type(sent[0]))
    }

    @Test
    fun theAnswersTypeIsTheMethodThePageReported() {
        for (method in VerificationMethods.PAGE_COMPLETES) {
            HumanVerification.addPending(HumanVerification.solved("t-$method", method, TWO_FACTOR, A))
            call(request("auth/v4/2fa", A, method = "POST"))
            assertEquals(method, type(sent.last()))
            assertEquals("t-$method", token(sent.last()))
        }
    }

    @Test
    fun theSecondFactorTokenGoesWithTheSecondFactorAndNotTheSignIn() {
        HumanVerification.addPending(HumanVerification.solved("solved-3", "captcha", TWO_FACTOR, A))
        call(request("auth/v4", null, method = "POST"))
        call(request("auth/v4/2fa", A, method = "POST"))
        assertEquals(listOf(null, "solved-3"), sent.map { token(it) })
    }

    @Test
    fun theTargetIsTheRequestThatAskedWhateverTheBaseUrl() {
        val salts = HumanVerification.targetOf(request("core/v4/keys/salts", A))
        assertEquals(HumanVerification.Target("GET", "/core/v4/keys/salts"), salts)
        val underApi = HumanVerification.targetOf(Request.Builder().url("https://mail.proton.me/api/addresses").get().build())
        assertEquals(HumanVerification.Target("GET", "/api/addresses"), underApi)
        val p = HumanVerification.solved("t", "captcha", underApi, A)
        assertTrue(HumanVerification.answers(p, "GET", "/api/addresses", A))
        assertFalse(HumanVerification.answers(p, "GET", "/api/core/v4/addresses/keys", A))
        // The sign-in, its info step and the second factor are three different requests.
        val signIn = HumanVerification.solved("t", "captcha", HumanVerification.targetOf(request("auth/v4", null, method = "POST")), null)
        assertFalse(HumanVerification.answers(signIn, "POST", "/auth/v4/info", null))
        assertFalse(HumanVerification.answers(signIn, "POST", "/auth/v4/2fa", A))
    }

    @Test
    fun aSyncCallProtonAsksToVerifyMarksItsAccountWithOneWarning() {
        verifyPaths = setOf("contacts/v4/contacts", "calendar/v1")
        assertEquals(422, call(request("contacts/v4/contacts", A)))
        assertEquals(422, call(request("calendar/v1", A)))
        assertTrue(HumanVerification.isRequired(A))
        assertFalse(HumanVerification.isRequired(B))
        assertEquals("one warning per account, not one per call", 1, warnings.size)
        assertTrue(warnings[0], warnings[0].contains("Code 9001") && warnings[0].contains(A))
        assertFalse("no verification token in the log line", warnings[0].contains("challenge"))
    }

    @Test
    fun anInviteEmailRefusedForAVerificationNeverMarksItsAccount() {
        verifyPaths = setOf("mail/v4/messages", "mail/v4/attachments")
        assertEquals(422, call(request("mail/v4/messages", A, method = "POST")))
        assertEquals(422, call(request("mail/v4/attachments", A, method = "POST")))
        assertFalse(HumanVerification.isRequired(A))
        assertTrue(warnings.isEmpty())
        assertTrue(HumanVerification.marksAccount("/contacts/v4/contacts"))
        assertTrue(HumanVerification.marksAccount("/api/core/v4/keys/salts"))
    }

    @Test
    fun theSignInScreensOwnCallsAndTheSignInItselfNeverMark() {
        verifyPaths = setOf("users", "auth/v4")
        call(ofScreen(request("users", A), HumanVerification.SignInOwner())) // answered on the sign-in screen itself
        call(request("auth/v4", null, method = "POST")) // no account yet; the sign-in has its own CAPTCHA path
        assertFalse(HumanVerification.isRequired(A))
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun aSyncOfTheAccountStillMarksWhileItsSignInScreenIsOpen() {
        // Up to the first 2.2.5 build an account name stood for the sign-in screen's calls (interactiveAccount), which
        // also kept the account's own syncs from being marked while it re-authenticated. The tag tells them apart.
        val screen = HumanVerification.SignInOwner()
        screen.hold(AccountSession(A, accessToken = "attempt", refreshToken = "attempt-refresh", uid = "attempt-uid"))
        verifyPaths = setOf("contacts/v4/contacts")
        call(request("contacts/v4/contacts", A))
        assertTrue(HumanVerification.isRequired(A))
    }

    @Test
    fun onlyA422WithCode9001IsAVerificationRequest() {
        assertTrue(HumanVerification.isVerificationRequired(422, VERIFY))
        assertFalse("a wrong password", HumanVerification.isVerificationRequired(422, """{"Code":8002,"Error":"x"}"""))
        assertFalse("another status", HumanVerification.isVerificationRequired(400, VERIFY))
        assertFalse(HumanVerification.isVerificationRequired(422, null))
        assertFalse(HumanVerification.isVerificationRequired(422, "not json"))
    }

    @Test
    fun aMarkCountsForItsWindowOnlyAndASignInClearsIt() {
        HumanVerification.markRequired(A, nowMs = 1_000)
        assertTrue(HumanVerification.isRequired(A, withinMs = 500, nowMs = 1_400))
        assertFalse(HumanVerification.isRequired(A, withinMs = 500, nowMs = 1_600))
        assertFalse("a stale mark is dropped", HumanVerification.isRequired(A, withinMs = 10_000, nowMs = 1_700))
        HumanVerification.markRequired(B)
        HumanVerification.clear(B)
        assertFalse(HumanVerification.isRequired(B))
    }

    @Test
    fun onlyA9001TheSyncSawItselfMakesItsFailureAVerificationFailure() {
        HumanVerification.markRequired(A, nowMs = 1_000)
        assertTrue("seen during this sync", HumanVerification.isRequired(A, sinceMs = 900, nowMs = 1_100))
        assertFalse("an earlier sync's", HumanVerification.isRequired(A, sinceMs = 1_050, nowMs = 1_100))
        HumanVerification.markRequired(A, nowMs = 1_200) // asked again during this sync: the mark is renewed
        assertTrue(HumanVerification.isRequired(A, sinceMs = 1_050, nowMs = 1_300))
    }

    @Test
    fun theCardExplainsAVerificationFailure() {
        for (retries in listOf(true, false)) {
            assertEquals(
                R.string.error_verification_required,
                SyncNotificationHelper.friendlyMessageRes(HumanVerification.SYNC_FAILURE_REASON, retries),
            )
        }
        assertEquals(R.string.error_request_rejected, SyncNotificationHelper.friendlyMessageRes("HTTP 422 (Code 2001: x)", true))
    }

    @Test
    fun theVerificationFailureRecordsArePerTypeAndAccountAndNeverExported() {
        // Stored per sync type (SyncUtils.noteVerificationFailure): the notification and the pause come down once no type
        // is left failing that way, in this process or a later one.
        for (type in listOf("contacts", "calendar")) {
            val key = SyncPreferences.verificationFailedKey(type, A)
            assertTrue(SyncPreferences.ACCOUNT_SCOPED_PREFIXES.contains("verification_failed_${type}_"))
            assertEquals(listOf(A), SyncPreferences.accountNamesOfKey(key))
            assertFalse(BackupSettings.isExportable(key))
        }
    }

    @Test
    fun aPauseNeverOutlastsItsLengthAndASetBackClockNeverHoldsARepostBack() {
        val pause = SyncPreferences.SYNC_PAUSE_AFTER_AUTH_FAIL_MS
        assertTrue(SyncUtils.pauseActive(until = 1_000 + pause, now = 1_000))
        assertFalse("ended", SyncUtils.pauseActive(until = 1_000, now = 1_000))
        assertFalse("the clock went back a day after it began", SyncUtils.pauseActive(until = 1_000 + pause, now = 1_000 - 86_400_000))
        val repost = SyncPreferences.VERIFICATION_REPOST_MS
        assertTrue("never posted", SyncUtils.repostDue(last = 0, now = 5_000_000_000))
        assertFalse("posted a minute ago", SyncUtils.repostDue(last = 10_000_000, now = 10_060_000))
        assertTrue(SyncUtils.repostDue(last = 10_000_000, now = 10_000_000 + repost))
        assertTrue("the clock went back since", SyncUtils.repostDue(last = 10_000_000, now = 9_000_000))
    }

    @Test
    fun aClosingScreenDropsOnlyTheAnswersItSetItself() {
        val mine = listOf(
            HumanVerification.solved("mine-1", "captcha", SIGN_IN, null),
            HumanVerification.solved("mine-2", "email", INFO, null),
        )
        mine.forEach { HumanVerification.addPending(it) }
        val other = HumanVerification.solved("other", "captcha", TWO_FACTOR, A)
        HumanVerification.addPending(other)
        HumanVerification.dropPendings(mine)
        assertEquals("another screen's answer stays", 1, HumanVerification.waitingCount())
        call(request("auth/v4/2fa", A, method = "POST"))
        assertEquals("other", token(sent.single()))
        // Told apart by identity: an equal-looking answer another screen set is not one of mine.
        HumanVerification.addPending(HumanVerification.solved("mine-1", "captcha", SIGN_IN, null))
        HumanVerification.dropPendings(mine)
        assertEquals(1, HumanVerification.waitingCount())
    }

    @Test
    fun theDebugFixtureAnswersItsAccountWithoutTheNetwork() {
        AuthInterceptor.debugAnswerVerificationRequiredFor = A
        assertEquals(422, call(request("contacts/v4/contacts", A)))
        assertEquals(200, call(request("contacts/v4/contacts", B)))
        assertEquals(200, call(request("auth/v4", null, method = "POST")))
        assertEquals("only B's call and the sign-in reached Proton", 2, sent.size)
        assertTrue(HumanVerification.isRequired(A))
    }

    @Test
    fun theDebugFixtureLeavesTheSignInScreensOwnCallsAlone() {
        AuthInterceptor.debugAnswerVerificationRequiredFor = A
        val screen = HumanVerification.SignInOwner()
        assertEquals("its answer has no verification page to show", 200, call(ofScreen(request("users", A), screen)))
        assertEquals(1, sent.size)
        assertEquals("the account's own call gets it", 422, call(request("users", A)))
    }

    @Test
    fun aPendingVerificationNeverPrintsItsToken() {
        val text = HumanVerification.solved("fixture@example.com:123456", "email", SIGN_IN, null).toString()
        assertFalse(text, text.contains("123456") || text.contains("example.com"))
        assertTrue(text, text.contains("type=email"))
    }

    @Test
    fun theSignInFixtureAnswersTheSignInsOwnCallsWithoutTheNetwork() {
        AuthInterceptor.debugSignInScript = AuthInterceptor.DebugSignInScript("""{"Code":10406,"Error":"x"}""", Long.MAX_VALUE)
        HumanVerification.addPending(HumanVerification.solved("ANSWER-TOKEN-1", "sms", INFO, null))
        assertEquals(422, call(request("auth/v4/info", null, method = "POST")))
        assertEquals(422, call(request("auth/v4", null, method = "POST")))
        assertEquals(200, call(request("users", A)))
        assertEquals("only the user information call reached Proton", 1, sent.size)
        assertTrue(warnings[0], warnings[0].contains("call 1") && warnings[0].contains("present") && warnings[0].contains("type=sms"))
        assertFalse("never the answer itself", warnings.any { it.contains("ANSWER-TOKEN-1") })
        assertTrue(warnings[1], warnings[1].contains("call 2") && warnings[1].contains("absent"))
        AuthInterceptor.debugSignInScript = AuthInterceptor.DebugSignInScript("x", expiresAtMs = 0)
        assertEquals("an expired fixture lets the call through", 200, call(request("auth/v4/info", null, method = "POST")))
        assertNull(AuthInterceptor.debugSignInScript)
    }

    companion object {
        private const val A = "a@example.com"
        private const val B = "b@example.com"
        private const val BASE = "https://mail-api.proton.me/"
        private val JSON = "application/json".toMediaType()
        private const val OK = """{"Code":1000}"""
        private val INFO = HumanVerification.Target("POST", "/auth/v4/info")
        private val SIGN_IN = HumanVerification.Target("POST", "/auth/v4")
        private val USER_INFO = HumanVerification.Target("GET", "/users")
        private val TWO_FACTOR = HumanVerification.Target("POST", "/auth/v4/2fa")
        private const val VERIFY = """{"Code":9001,"Error":"Human verification required",""" +
            """"Details":{"HumanVerificationToken":"challenge","HumanVerificationMethods":["captcha"]}}"""
    }
}
