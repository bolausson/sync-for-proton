package me.proton.sync.api

import com.google.gson.Gson
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SecretFields
import me.proton.sync.SyncLog
import me.proton.sync.api.models.RefreshTokenRequest
import me.proton.sync.api.models.RefreshTokenResponse
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * One-shot, blocking refresh-token → access-token exchange, independent of the
 * per-account OkHttp/Retrofit stack.
 *
 * [TokenRefreshAuthenticator] only fires reactively on a 401 from a live request.
 * Some flows need to mint an access token *proactively* — notably a backup-restored
 * session, which arrives with only a refresh token (empty access token) and would
 * otherwise be turned away by the sync preflight before any request is made
 * ([me.proton.sync.SyncUtils.runSyncPreflight]). This centralizes the exact
 * `auth/v4/refresh` request the authenticator builds so the two cannot drift.
 *
 * Call on a background thread (it performs a synchronous HTTP call).
 */
object TokenRefresher {

    private const val TAG = "TokenRefresher"
    private val client = OkHttpClient.Builder().build()
    private val gson = Gson()

    /** A refresh's new tokens and their session id. toString never prints them (2.2.10, found with B-023). */
    data class Tokens(val accessToken: String, val refreshToken: String, val uid: String) {
        override fun toString(): String =
            "Tokens(accessToken=${SecretFields.shown(accessToken)}, refreshToken=${SecretFields.shown(refreshToken)}, " +
                "uid=${SecretFields.shown(uid)})"
    }

    /**
     * How a refresh went (2.2.10, B-023). Up to 2.2.9 every failure was the same null, and the sync preflight asked the
     * user to sign in again, and paused the account's syncs for 30 minutes, when the phone simply had no network at
     * the first sync after a restore. [detail] is Proton's status and Code, or the exception's class, for the log.
     */
    sealed class Outcome {
        class Refreshed(val tokens: Tokens) : Outcome()

        /** Proton refused the refresh token ([SessionRefusals.isRefusal]): the session is over. */
        class Refused(val detail: String) : Outcome()

        /**
         * Anything else (no network, a rate limit, a server error, an odd answer): the session may still be valid.
         * [reason] is what the failed run records for it (SessionRefusals.unansweredReason): the status, or the network
         * cause, which the failure notification and the account card name.
         */
        class Failed(val detail: String, val reason: String) : Outcome()
    }

    fun refresh(uid: String, refreshToken: String): Outcome {
        // Nothing to refresh with: no later try can do better, so it is the session's end, as Proton refusing it would be.
        if (uid.isEmpty() || refreshToken.isEmpty()) return Outcome.Refused("no session id or refresh token")
        // The debug build's session-refusal fixture answers a refresh of its session as refused, without the network.
        val outcome = SessionRefusals.debugRefreshAnswer(uid)?.let { (status, body) -> outcomeOf(status, body) }
            ?: exchange(uid, refreshToken)
        // Code and Error only (ProtonApiError), never the body (tokens)
        when (outcome) {
            is Outcome.Refreshed -> {}
            is Outcome.Refused -> SyncLog.w(TAG, "Refresh refused: ${outcome.detail}; the session is over")
            is Outcome.Failed -> SyncLog.w(TAG, "Refresh failed: ${outcome.detail}")
        }
        return outcome
    }

    /** POST auth/v4/refresh for the session [uid] with its [refreshToken], and what the answer means ([outcomeOf]). */
    private fun exchange(uid: String, refreshToken: String): Outcome {
        val body = gson.toJson(RefreshTokenRequest(refreshToken = refreshToken, uid = uid))
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url(ProtonSyncApp.BASE_URL + "auth/v4/refresh")
            .post(body)
            .header("x-pm-uid", uid)
            .header("x-pm-appversion", ProtonSyncApp.APP_VERSION)
            .header("x-pm-apiversion", "3")
            .header("Accept", "application/vnd.protonmail.v1+json")
            .build()
        return try {
            val (status, respBody) = send(client, request)
            outcomeOf(status, respBody)
        } catch (e: Exception) {
            Outcome.Failed(e.javaClass.simpleName, SessionRefusals.unansweredReason(null, e))
        }
    }

    /**
     * Sends [request], a POST auth/v4/refresh, on [client] (TokenRefreshAuthenticator's, or this object's own): Proton's
     * status and body. Asked once more when Proton answered 429 with a wait of under 10 seconds ([rateLimitWaitMs]), as
     * WebClients' refresh does (refreshHandlers.ts, retryHandler.ts) and go-proton-api's client does for every request
     * (2.2.10, B-023): the refresh clients go without AuthInterceptor and its 429 retries, so a refresh turned away for a
     * moment failed the run's call. Proton did not take the refresh token then, so the same one goes again. Throws what the
     * call throws; an interrupted wait keeps the 429. [sleep] and [log] stand in for the thread and SyncLog in a JVM test.
     */
    internal fun send(
        client: OkHttpClient,
        request: Request,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        log: (String) -> Unit = { SyncLog.i(TAG, it) },
    ): Pair<Int, String?> {
        var wait: Long? = null
        val first = client.newCall(request).execute().use { resp ->
            wait = rateLimitWaitMs(resp.code, resp.header("Retry-After"))
            resp.code to resp.body?.string()
        }
        val waitMs = wait ?: return first
        log("Refresh: too many requests; asking once more in ${waitMs / 1000} s")
        try {
            sleep(waitMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return first
        }
        return client.newCall(request).execute().use { it.code to it.body?.string() }
    }

    /**
     * How long [send] waits before asking once more, for an answer with the HTTP status [status] and the Retry-After
     * header [retryAfter] (seconds): only for a 429, and only a wait of under 10 seconds (WebClients' RETRY_DELAY_MAX: a
     * longer one is not waited for, and the call fails as it is). A 429 without the header waits a second, as
     * AuthInterceptor's first retry does. Null: no second try. Pure: a JVM test runs it.
     */
    internal fun rateLimitWaitMs(status: Int, retryAfter: String?): Long? {
        if (status != 429) return null
        val seconds = if (retryAfter.isNullOrBlank()) 1L else retryAfter.trim().toLongOrNull() ?: return null
        return if (seconds in 0 until RETRY_WAIT_LIMIT_S) seconds * 1000 else null
    }

    /** The longest wait [send] makes for a 429, exclusive, in seconds: WebClients' RETRY_DELAY_MAX. */
    private const val RETRY_WAIT_LIMIT_S = 10L

    /**
     * What Proton's answer [respBody] with the HTTP status [status] means for the session (2.2.10, B-023): new tokens, a
     * refused refresh token ([SessionRefusals.isRefusal], also Code 10013 in an answer without tokens), or a failure that
     * says nothing about the session. [Outcome.Refused] and [Outcome.Failed] carry the status and Proton's Code and Error
     * only, never the body. Pure: a JVM test runs it.
     */
    internal fun outcomeOf(status: Int, respBody: String?): Outcome {
        val detail = "HTTP $status" + ProtonApiError.describe(respBody)
        val code = ProtonApiError.parse(respBody)?.first
        if (status !in 200..299) {
            return if (SessionRefusals.isRefusal(status, code)) Outcome.Refused(detail)
            else Outcome.Failed(detail, SessionRefusals.unansweredReason(status, null, code))
        }
        val tokens = runCatching { gson.fromJson(respBody, RefreshTokenResponse::class.java) }.getOrNull()
        // Read as nullable: Gson leaves a missing field null whatever the model declares.
        val access: String? = tokens?.accessToken
        val refresh: String? = tokens?.refreshToken
        if (tokens != null && tokens.code == 1000 && !access.isNullOrEmpty() && !refresh.isNullOrEmpty()) {
            return Outcome.Refreshed(Tokens(access, refresh, uidOf(tokens)))
        }
        return if (code == ProtonApiError.CODE_REFRESH_TOKEN_INVALID) Outcome.Refused(detail)
        else Outcome.Failed(detail, SessionRefusals.unansweredReason(status, null))
    }

    /** The answer's session id; empty when it has none (the caller keeps the id it refreshed). */
    private fun uidOf(tokens: RefreshTokenResponse): String {
        val uid: String? = tokens.uid
        return uid.orEmpty()
    }
}
