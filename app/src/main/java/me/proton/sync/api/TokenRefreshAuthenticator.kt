package me.proton.sync.api

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import me.proton.sync.SyncLog
import com.google.gson.Gson
import me.proton.sync.ProtonSyncApp
import me.proton.sync.account.AccountSession
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.account.PendingSessionEnds
import me.proton.sync.api.models.RefreshTokenRequest
import me.proton.sync.api.models.RefreshTokenResponse
import okhttp3.Authenticator
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TokenRefreshAuthenticator @Inject constructor(
    private val sessionManager: AccountSessionManager,
    @ApplicationContext private val context: Context,
) : Authenticator {

    /**
     * Every refresh of an account's own session runs under this one lock: this class's and the sync preflight's
     * (SyncUtils.runSyncPreflight, a backup-restored session without an access token). Proton retires a refresh token
     * once it is used, so two refreshes of one session at once leave one of them refused, and a refusal ends the session
     * here since 2.2.10 (B-023): the preflight's own lock no longer kept it apart from this one.
     */
    private val lock = REFRESH_LOCK
    private val gson = Gson()

    /** Its own client, without AuthInterceptor (and so without its 429 retries): TokenRefresher.send retries a short 429. */
    private val refreshClient = OkHttpClient.Builder().build()

    override fun authenticate(route: Route?, response: Response): Request? {
        // response.request is the request AuthInterceptor built, tag included (AccountTag.kt), and every
        // retry below is made with newBuilder(), which keeps the tag. The account name is never a header.
        val accountName = response.request.protonAccountName()
        val path = response.request.url.encodedPath
        SyncLog.d(TAG, "401 on $path")

        // A 401 from an authentication endpoint is an authentication failure, not an expired
        // access token, and refreshing cannot fix it. Worse, it hides the real error: a 401
        // from /auth/v4/2fa sent us off to /auth/v4/refresh with a pre-2FA session (scope
        // "self parent user twofactor"), which answered 422, and the caller was left with
        // refresh noise instead of the reason its 2FA was rejected. Seen in the field, and it
        // cost several rounds of diagnosis.
        if (NO_REFRESH_SUFFIXES.any { path.endsWith(it) }) {
            SyncLog.i(TAG, "Not refreshing: $path is an auth endpoint, so 401 means the request was rejected")
            return null
        }

        // A sign-in's own call (its screen's tag, 2.2.5) is never refreshed: Proton created that session moments before,
        // and a refresh racing the screen letting the attempt go (or finishing with it) left a session valid on Proton
        // with tokens nobody held, or stored a rotated pair nobody kept. The 401 goes to the sign-in, which starts over
        // and ends its attempt (SessionRevoker refreshes it itself, only to end it).
        if (response.request.tag(HumanVerification.SignInOwner::class.java) != null) {
            SyncLog.i(TAG, "Not refreshing a sign-in's own session: the sign-in starts over")
            return null
        }

        // A 401 whose Code refuses the request itself, not the session (UnauthorizedCodes, 2.2.10): 2027 "Cannot edit
        // contact groups" on a free plan. Refreshing cannot change it, and it rotated the session's tokens for nothing.
        val peeked = try {
            response.peekBody(UnauthorizedCodes.PEEK_BYTES).string()
        } catch (e: Exception) {
            null
        }
        if (UnauthorizedCodes.refusesRequest(peeked)) {
            SyncLog.i(TAG, "Not refreshing: Proton refused the request itself${ProtonApiError.describe(peeked, withError = false)}, not the session")
            return null
        }

        if (accountName == null) {
            SyncLog.w(TAG, "No account on the request, cannot refresh token")
            return null
        }

        if (responseCount(response) >= 2) {
            SyncLog.w(TAG, "Too many retries")
            return null
        }

        synchronized(lock) {

            // Re-read session — another thread may have refreshed while we waited for the lock
            val latestSession = sessionManager.getSession(accountName) ?: return null

            if (latestSession.refreshToken.isEmpty()) {
                SyncLog.w(TAG, "No refresh token available")
                return null
            }

            // Check if the token used in the failed request differs from the current stored token
            // If so, another thread already refreshed: just retry with the new token. Also when the request went out
            // without one (2.2.10): a backup-restored session has none until the sync preflight refreshes it, and a
            // call made meanwhile refreshed it a second time, which Proton refuses once the preflight's refresh retired
            // the token (a refusal ends the session since B-023).
            val requestToken = response.request.header("Authorization")
                ?.removePrefix("Bearer ")
            if (latestSession.accessToken.isNotEmpty() && requestToken != latestSession.accessToken) {
                SyncLog.d(TAG, "Token already refreshed by another thread, retrying")
                return response.request.newBuilder()
                    .header("Authorization", "Bearer ${latestSession.accessToken}")
                    .header("x-pm-uid", latestSession.uid)
                    .build()
            }

            // A session whose refresh token Proton refused moments ago is not refreshed again (B-023, 2.2.10): Proton's
            // answer would be the same, and every call of a run asked it once more. The request fails as it is, and the
            // run that made it ends as an expired session (SessionRefusals.refusedSince).
            if (SessionRefusals.isKnownRefused(accountName, latestSession.uid, latestSession.refreshToken)) {
                SyncLog.d(TAG, "Not refreshing: Proton refused this session's refresh token less than 30 minutes ago")
                return null
            }

            // Do NOT log the session UID
            SyncLog.i(TAG, "Refreshing token...")
            val refreshRequest = RefreshTokenRequest(
                refreshToken = latestSession.refreshToken,
                uid = latestSession.uid
            )

            val jsonBody = gson.toJson(refreshRequest)
                .toRequestBody("application/json".toMediaType())

            val refreshHttpRequest = Request.Builder()
                .url(ProtonSyncApp.BASE_URL + "auth/v4/refresh")
                .post(jsonBody)
                .header("x-pm-uid", latestSession.uid)
                .header("x-pm-appversion", ProtonSyncApp.APP_VERSION)
                .header("x-pm-apiversion", "3")
                .header("Accept", "application/vnd.protonmail.v1+json")
                .build()

            try {
                // The debug build's session-refusal fixture answers a refresh of its session as refused (or unavailable),
                // without the network. A real one is asked once more after a short 429 (TokenRefresher.send).
                val (status, body) = SessionRefusals.debugRefreshAnswer(latestSession.uid)
                    ?: TokenRefresher.send(refreshClient, refreshHttpRequest, log = { SyncLog.i(TAG, it) })

                if (status in 200..299) {
                    val newTokens = gson.fromJson(body, RefreshTokenResponse::class.java)

                    if (newTokens != null && newTokens.code == 1000) {
                        // Of the session refreshed: its copies only (2.2.5). When the account holds another session by
                        // now (a re-authentication finished while this refresh was in flight, and is ending this one with
                        // its old tokens, which Proton has just rotated and so takes for gone), the refreshed session is
                        // ended here with its new tokens, and the request goes on with the account's own session, the
                        // one the re-authentication stored: failing it as an expired session read as "sign in again".
                        if (!sessionManager.updateTokens(accountName, latestSession.uid, newTokens.accessToken, newTokens.refreshToken)) {
                            SyncLog.i(TAG, "Token refreshed for a session the account no longer uses; ending it")
                            if (!SessionRevoker.endNowBlocking(latestSession.uid, newTokens.accessToken)) {
                                // Only these new tokens can end it now: recorded for the next start.
                                PendingSessionEnds.remember(
                                    context,
                                    AccountSession(
                                        accountName = accountName,
                                        accessToken = newTokens.accessToken,
                                        refreshToken = newTokens.refreshToken,
                                        uid = latestSession.uid,
                                    ),
                                )
                            }
                            return retryWithCurrentSession(response, accountName, latestSession.uid)
                        }

                        SyncLog.i(TAG, "Token refreshed successfully")

                        return response.request.newBuilder()
                            .header("Authorization", "Bearer ${newTokens.accessToken}")
                            .header("x-pm-uid", newTokens.uid)
                            .build()
                    } else {
                        // Code and Error only (ProtonApiError), never the body: a refresh reply carries tokens
                        SyncLog.w(TAG, "Token refresh response error: code=${newTokens?.code}" + ProtonApiError.describe(body))
                        if (newTokens?.code == ProtonApiError.CODE_REFRESH_TOKEN_INVALID) noteRefusal(accountName, latestSession)
                        else SessionRefusals.markUnanswered(accountName, SessionRefusals.unansweredReason(status, null))
                    }
                } else {
                    // Code and Error only (ProtonApiError), never the body: a refresh reply carries tokens.
                    // This is where a refused refresh token (10013) shows up. Any other answer (a 429, a 5xx, a 409) says
                    // nothing about the session (2.2.10): the run that meets it fails as an IO error with this reason,
                    // never as an expired session (SyncUtils.savePostSyncResult).
                    SyncLog.w(TAG, "Token refresh HTTP error: $status" + ProtonApiError.describe(body))
                    val code = ProtonApiError.parse(body)?.first
                    if (SessionRefusals.isRefusal(status, code)) noteRefusal(accountName, latestSession)
                    else SessionRefusals.markUnanswered(accountName, SessionRefusals.unansweredReason(status, null, code))
                }
            } catch (e: Exception) {
                SyncLog.e(TAG, "Token refresh failed", e)
                // No answer at all (no network, a timeout): the same, with the network cause as its reason.
                SessionRefusals.markUnanswered(accountName, SessionRefusals.unansweredReason(null, e))
            }

            // The refresh did not work, but the account may hold a new session by now (a re-authentication finished while
            // it was in flight, and its end of this one may have retired the refresh token first): the request goes on
            // with that one rather than failing as an expired session, which reads as "sign in again".
            return retryWithCurrentSession(response, accountName, latestSession.uid)
        }
    }

    /**
     * Proton refused the refresh token of [refused], [accountName]'s session (B-023, 2.2.10): the session is over, and the
     * account is marked ([SessionRefusals.mark]), so the run that met it asks the user to sign in again and pauses
     * (SyncUtils.savePostSyncResult) instead of failing like any other run. Not when the account holds other tokens by
     * now (a sign-in stored a new session, or a restore another refresh token): Proton refused tokens it no longer uses.
     */
    private fun noteRefusal(accountName: String, refused: AccountSession) {
        val current = sessionManager.getSession(accountName)
        if (current == null || current.uid != refused.uid || current.refreshToken != refused.refreshToken) {
            SyncLog.i(TAG, "A refresh of tokens $accountName no longer holds was refused; its current session is left as it is")
            return
        }
        SessionRefusals.mark(accountName, refused.uid, refused.refreshToken)
        SyncLog.w(TAG, "Proton refused the refresh token of $accountName: the session is over, the account has to sign in again")
    }

    /**
     * The request again with the account's own session, when that is another session than [replacedUid] and usable (a
     * re-authentication stored it meanwhile); null otherwise, and the request fails as it is.
     */
    private fun retryWithCurrentSession(response: Response, accountName: String, replacedUid: String): Request? {
        val current = sessionManager.getSession(accountName)
            ?.takeIf { it.uid != replacedUid && it.uid.isNotEmpty() && it.accessToken.isNotEmpty() } ?: return null
        SyncLog.i(TAG, "Retrying with the session a new sign-in stored meanwhile")
        return response.request.newBuilder()
            .header("Authorization", "Bearer ${current.accessToken}")
            .header("x-pm-uid", current.uid)
            .build()
    }

    private fun responseCount(response: Response): Int {
        var count = 1
        var prior = response.priorResponse
        while (prior != null) {
            count++
            prior = prior.priorResponse
        }
        return count
    }

    companion object {
        private const val TAG = "TokenRefresh"

        /** The lock of every refresh of an account's own session (see [lock]); the sync preflight's refresh takes it too. */
        internal val REFRESH_LOCK = Any()

        /**
         * Endpoints where a 401 is the answer, not a symptom.
         *
         * Matched by suffix rather than equality so a change of API prefix cannot silently
         * re-enable the behaviour. `/auth/v4` does not match `/auth/v4/2fa`, so each entry
         * has to be listed.
         */
        private val NO_REFRESH_SUFFIXES = listOf(
            "/auth/v4",
            "/auth/v4/info",
            "/auth/v4/2fa",
            "/auth/v4/refresh",
        )
    }
}
