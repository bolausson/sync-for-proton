package me.proton.sync.api

import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncLog
import me.proton.sync.account.AccountSession
import me.proton.sync.account.AccountSessionManager
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthInterceptor internal constructor(
    /** Where this class's warning goes. A function so a JVM test can stand in for SyncLog (android.util.Log). */
    private val warn: (String) -> Unit = { SyncLog.w(TAG, it) },
    /** The session for an account name. A function so a JVM test can stand in for AccountSessionManager. */
    private val sessionFor: (String) -> AccountSession?
) : Interceptor {

    @Inject constructor(sessionManager: AccountSessionManager) : this(sessionFor = { sessionManager.getSession(it) })

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        val path = originalRequest.url.encodedPath

        // Which /auth/v4 calls go out WITHOUT a token. The rule is in AuthEndpointRules.kt, where it can
        // be tested: it is easy to get subtly wrong and wrong in either direction fails silently.
        val isAuthEndpoint = isUnauthenticatedAuthCall(path, originalRequest.method)

        // The account comes from the request's tag (Retrofit's @Tag, see AccountTag.kt), never from a
        // header: nothing that identifies the account by its local name is sent to Proton.
        val accountName = originalRequest.protonAccountName()
            ?: currentAccount.get()

        val requestBuilder = originalRequest.newBuilder()
            .header("x-pm-appversion", ProtonSyncApp.APP_VERSION)
            .header("x-pm-apiversion", "3")
            .header("Accept", "application/vnd.protonmail.v1+json")

        // Tag the request so TokenRefreshAuthenticator finds the account on a 401. newBuilder() already
        // copied Retrofit's tag; this covers a name that came from the ThreadLocal. A tag, never sent.
        if (accountName != null) {
            requestBuilder.protonAccountName(accountName)
        }
        // And with the mark that tells an attempt without an answer, should OkHttp repeat this call by itself. A tag too.
        UnansweredAttempt.watch(requestBuilder, originalRequest)

        // The sign-in screen this request belongs to (a Retrofit tag of its own type, never sent): set on every call
        // of a sign-in, null on everything else.
        val signInOwner = originalRequest.tag(HumanVerification.SignInOwner::class.java)

        // A request that already carries its own credentials keeps them. The sign-out on account removal
        // is the reason: it runs while the account is being torn down, so it brings the token it captured
        // beforehand, and looking one up here would find nothing and silently strip it.
        val carriesOwnAuth = originalRequest.header("Authorization") != null
        if (!isAuthEndpoint && !carriesOwnAuth) {
            // A sign-in's call goes out with that screen's own attempt (SignInOwner.session), never with the account's
            // session, which the sign-in replaces only once it finishes, and without credentials when the screen holds
            // none; every other call with the session of its account.
            val session = HumanVerification.sessionOf(signInOwner, accountName, sessionFor)
            if (session != null && session.accessToken.isNotEmpty()) {
                requestBuilder.header("Authorization", "Bearer ${session.accessToken}")
                requestBuilder.header("x-pm-uid", session.uid)
            }
        }

        // A solved human verification goes with the one request it answers (HumanVerification): the sign-in, or a call
        // that Proton answered with Code 9001 after it, which the sign-in screen retries, as the type the page reported
        // (captcha, email, sms, ...). Until 2.2.3 it went with POST auth/v4 only, so a 9001 on the user information call
        // that follows ended the sign-in.
        HumanVerification.takePending(originalRequest.method, path, accountName, signInOwner)?.let { solved ->
            requestBuilder.header("x-pm-human-verification-token", solved.token)
            requestBuilder.header("x-pm-human-verification-token-type", solved.tokenType)
        }

        // Honour any in-progress global rate-limit pause from a sibling request
        // before we send. Without this, all parallel coroutines back off then resume
        // simultaneously and slam Proton's rate limiter again on the very next burst.
        awaitGlobalThrottle()

        // Execute request with HTTP 429 rate limit retry. We retry up to MAX_429_RETRIES
        // times with exponential backoff (capped at 30 s per attempt). The first wait
        // honours the server's Retry-After; subsequent waits double, with light jitter
        // to avoid thundering-herd resumption when many parallel callers retry together.
        var response = debugSignIn(originalRequest, isAuthEndpoint, requestBuilder)
            ?: debugVerificationRequired(originalRequest, isAuthEndpoint, accountName, signInOwner)
            ?: debugSessionEnded(chain, requestBuilder.build(), isAuthEndpoint || carriesOwnAuth || signInOwner != null)
            ?: debugRefusal(originalRequest, isAuthEndpoint, accountName, signInOwner)
            ?: chain.proceed(requestBuilder.build()).also { debugLoseAnswer(it, originalRequest, isAuthEndpoint, accountName, signInOwner) }
        var attempt = 0
        while (response.code == 429 && attempt < MAX_429_RETRIES) {
            val serverHint = response.header("Retry-After")?.toLongOrNull()
            response.close()

            val baseSec = serverHint ?: (1L shl attempt).coerceAtMost(16)
            val jitterMs = (Math.random() * 500).toLong()
            val waitMs = (baseSec * 1000 + jitterMs).coerceAtMost(30_000)

            // Publish the pause window so other in-flight requests wait too.
            val until = System.currentTimeMillis() + waitMs
            updateThrottleUntil(until)

            try { Thread.sleep(waitMs) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return chain.proceed(requestBuilder.build())
            }
            attempt++
            response = chain.proceed(requestBuilder.build())
        }
        noteVerificationRequired(response, isAuthEndpoint || carriesOwnAuth || signInOwner != null, accountName, originalRequest.method, path)
        return response
    }

    /**
     * A request of a signed-in account that Proton answered with Code 9001 ("human verification required"), outside
     * the sign-in screen, marks the account ([HumanVerification.markRequired]): its sync then pauses and asks the user
     * to sign in again, where the verification can be answered, instead of failing with a generic error on every
     * call. An invite email's request never marks ([HumanVerification.marksAccount]), and neither does a request that
     * brings its own credentials (ending a session the app no longer uses, SessionRevoker: Proton asking there says
     * nothing about the account's current session) nor a sign-in's own call (its screen answers it). Only the start of
     * the path is logged (no ids), and never the body: it carries a verification token.
     */
    private fun noteVerificationRequired(response: Response, exempt: Boolean, accountName: String?, method: String, path: String) {
        if (response.code != 422 || exempt || accountName == null) return
        if (!HumanVerification.marksAccount(path)) return
        val body = try { response.peekBody(VERIFICATION_PEEK_BYTES).string() } catch (_: Exception) { return }
        if (!HumanVerification.isVerificationRequired(response.code, body)) return
        if (HumanVerification.markRequired(accountName)) {
            val area = path.split('/').filter { it.isNotEmpty() }.take(2).joinToString("/")
            warn("Proton asks for human verification (Code 9001) for $accountName ($method $area); the account has to sign in again")
        }
    }

    /**
     * The debug build's verification-probe fixture: a synthetic Code 9001 answer for every non-sign-in request of
     * [HumanVerification]'s debug account, without the network. Never for a sign-in's own call ([signInOwner], its
     * screen's tag): its answer carries no verification page, so a sign-in would end there instead of letting the
     * account sign in again. Null unless that debug-only fixture set the account; release builds have no code that
     * sets it.
     */
    private fun debugVerificationRequired(
        request: Request,
        isAuthEndpoint: Boolean,
        accountName: String?,
        signInOwner: HumanVerification.SignInOwner?,
    ): Response? {
        val fake = debugAnswerVerificationRequiredFor ?: return null
        if (isAuthEndpoint || accountName == null || accountName != fake) return null
        if (signInOwner != null) return null
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(422)
            .message("Unprocessable Entity")
            .body(DEBUG_VERIFICATION_BODY.toResponseBody("application/json".toMediaType()))
            .build()
    }

    /**
     * The debug build's refusal fixture (B-030, 2.2.10; RefusalFixture): Proton's refusal for the upload or the deletion
     * of the one event or contact armed for [accountName], answered here without the network, and logged with what it
     * answered (ids only). Never for a sign-in's call or one without an account. Null unless that debug-only fixture
     * armed a target for the account; release builds have no code that arms one. The body is read only for a request
     * whose method and path can be one of the target's.
     */
    private fun debugRefusal(
        request: Request,
        isAuthEndpoint: Boolean,
        accountName: String?,
        signInOwner: HumanVerification.SignInOwner?,
    ): Response? {
        if (isAuthEndpoint || accountName == null || signInOwner != null) return null
        val target = RefusalFixture.targetOf(accountName) ?: return null
        val answer = RefusalFixture.answerFor(target, request.method, request.url.pathSegments) { bodyText(request) }
            ?: return null
        warn("refusal-fixture answered ${answer.what} of $accountName: HTTP ${answer.code} (${target.mode.word})")
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(answer.code)
            .message(
                when (answer.code) {
                    200 -> "OK"
                    400 -> "Bad Request"
                    else -> "Unprocessable Entity"
                }
            )
            .body(answer.body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    /**
     * The refusal fixture's lost mode (RefusalFixture.Mode.LOST, 2.2.10, round 11): Proton's answer ([response]) to the upload
     * or the deletion of the one event or contact armed for [accountName] is dropped and the call ends as a read timeout does,
     * as when the connection is cut after Proton took the request. Logged with what it was (ids only) and the status it had.
     * Does nothing for any other request, and unless that debug-only fixture armed a target, as [debugRefusal].
     */
    private fun debugLoseAnswer(
        response: Response,
        request: Request,
        isAuthEndpoint: Boolean,
        accountName: String?,
        signInOwner: HumanVerification.SignInOwner?,
    ) {
        if (isAuthEndpoint || accountName == null || signInOwner != null) return
        val target = RefusalFixture.targetOf(accountName) ?: return
        val what = RefusalFixture.losesAnswer(target, request.method, request.url.pathSegments) { bodyText(request) } ?: return
        warn("refusal-fixture lost Proton's answer to $what of $accountName: HTTP ${response.code} (${target.mode.word})")
        response.close()
        throw java.net.SocketTimeoutException("timeout (refusal fixture, debug build)")
    }

    /** The request's body as text, for [debugRefusal]: Retrofit's bodies can be written more than once. */
    private fun bodyText(request: Request): String? = try {
        val buffer = okio.Buffer()
        request.body?.writeTo(buffer)
        buffer.readUtf8()
    } catch (_: Exception) {
        null
    }

    /**
     * The debug build's session-refusal fixture (B-023, 2.2.10; SessionRefusals.debugEndedSession): a request that goes out
     * with the fixture's session gets the 401 of a session Proton ended, without the network. OkHttp hands a 401 to
     * TokenRefreshAuthenticator only below this interceptor, so it is handed over here, as OkHttp would: its refresh of that
     * session is answered as refused (HTTP 422, Code 10013), also without the network, which ends the session as a real
     * refusal does. A retry it builds (a session a new sign-in stored meanwhile) goes out for real. Never for an auth
     * endpoint, a sign-in's own call or a request with its own credentials ([exempt]: ending a session the app no longer
     * uses goes to Proton). Null unless that debug-only fixture is armed; release builds have no code that arms it.
     */
    private fun debugSessionEnded(chain: Interceptor.Chain, request: Request, exempt: Boolean): Response? {
        val ended = SessionRefusals.debugEndedSession ?: return null
        if (exempt || request.header("x-pm-uid") != ended.uid) return null
        val unauthorized = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .body(SessionRefusals.DEBUG_UNAUTHORIZED_BODY.toResponseBody("application/json".toMediaType()))
            .build()
        val retry = ended.onUnauthorized(unauthorized) ?: return unauthorized
        return chain.proceed(retry)
    }

    /**
     * The debug build's signin-fixture (SignInFixtureDebug): a canned answer for each of the sign-in's own calls
     * (auth/v4/info and POST auth/v4) while it is armed, without the network, so a sign-in with made-up values never
     * reaches Proton. The first call gets the fixture's answer (10406, or a 9001 with its methods), each later one a
     * refused verification (12087), which ends the fixture's sign-in. Logs whether each call carried a verification
     * answer and its type, never the answer. Null unless that debug-only fixture armed it; release builds have no code
     * that sets it.
     */
    private fun debugSignIn(request: Request, isAuthEndpoint: Boolean, builder: Request.Builder): Response? {
        val script = debugSignInScript ?: return null
        if (!isAuthEndpoint) return null
        if (System.currentTimeMillis() > script.expiresAtMs) {
            debugSignInScript = null
            return null
        }
        val built = builder.build()
        val call = script.calls.incrementAndGet()
        val answered = built.header("x-pm-human-verification-token") != null
        val type = built.header("x-pm-human-verification-token-type") ?: "none"
        warn(
            "signin-fixture answered ${request.method} ${request.url.encodedPath}: call $call, " +
                "verification answer ${if (answered) "present" else "absent"}, type=$type"
        )
        return Response.Builder()
            .request(built)
            .protocol(Protocol.HTTP_1_1)
            .code(422)
            .message("Unprocessable Entity")
            .body((if (call == 1 || (script.twice && call == 2)) script.first else DEBUG_REFUSED_VERIFICATION_BODY).toResponseBody("application/json".toMediaType()))
            .build()
    }

    /**
     * The signin-fixture's canned sign-in: [first] answers the first call (and the second too when [twice]: Proton asking
     * again on the retry); ends at [expiresAtMs] at the latest.
     */
    class DebugSignInScript(val first: String, val expiresAtMs: Long, val twice: Boolean = false) {
        internal val calls = java.util.concurrent.atomic.AtomicInteger()
    }

    /** Block until the shared throttle window has elapsed, if one is active. */
    private fun awaitGlobalThrottle() {
        while (true) {
            val until = throttleUntilMs.get()
            val now = System.currentTimeMillis()
            val remaining = until - now
            if (remaining <= 0) return
            try { Thread.sleep(remaining.coerceAtMost(30_000)) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    /** Atomically advance the shared throttle deadline (only ever forwards). */
    private fun updateThrottleUntil(target: Long) {
        while (true) {
            val current = throttleUntilMs.get()
            if (target <= current) return
            if (throttleUntilMs.compareAndSet(current, target)) return
        }
    }

    companion object {
        private const val TAG = "AuthInterceptor"

        /** Enough for a Proton error body; a 9001 body is a few hundred bytes. */
        private const val VERIFICATION_PEEK_BYTES = 16_384L

        /** What the verification-probe fixture answers: Proton's shape, with no token. */
        private const val DEBUG_VERIFICATION_BODY =
            "{\"Code\":9001,\"Error\":\"Human verification required (debug fixture)\"," +
                "\"Details\":{\"HumanVerificationMethods\":[\"captcha\"]}}"

        /** Set only by the debug build's verification-probe fixture (an account name); see [debugVerificationRequired]. */
        @Volatile var debugAnswerVerificationRequiredFor: String? = null

        /** What the signin-fixture answers a sign-in call after its first: a refused verification. */
        private const val DEBUG_REFUSED_VERIFICATION_BODY =
            "{\"Code\":12087,\"Error\":\"Invalid verification token (debug fixture)\"}"

        /** Set only by the debug build's signin-fixture (SignInFixtureDebug); see [debugSignIn]. */
        @Volatile var debugSignInScript: DebugSignInScript? = null

        /**
         * Fallback account for a request without a tag. It is only seen by a call executed synchronously
         * on the thread that set it. Retrofit's suspend calls run through Call.enqueue on OkHttp's
         * dispatcher threads, where this is never set, so every [ProtonApiClient] call is routed by its
         * own `@Tag accountName` alone, and a call without one goes out with no token.
         */
        val currentAccount = ThreadLocal<String?>()

        /**
         * Shared rate-limit deadline (epoch ms). When one request sees 429 it
         * publishes the Retry-After window here so any sibling coroutine about
         * to fire its own request waits for the same window instead of piling
         * back into Proton's limiter immediately.
         */
        private val throttleUntilMs = AtomicLong(0)

        private const val MAX_429_RETRIES = 5

        inline fun <T> withAccount(accountName: String, block: () -> T): T {
            val previous = currentAccount.get()
            currentAccount.set(accountName)
            try {
                return block()
            } finally {
                currentAccount.set(previous)
            }
        }
    }
}
