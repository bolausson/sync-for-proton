package me.proton.sync.api

import me.proton.sync.account.AccountSession
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

/**
 * Proton's human verification (Code 9001) on requests other than the sign-in itself.
 *
 * Proton can demand it on ANY call, not only on POST auth/v4. A customer's log (2026-12-05) showed
 * 9001 on every request from the phone, and again on the user-information call right after a sign-in whose CAPTCHA
 * had just been solved: the app sent the solved token with POST auth/v4 only, so the sign-in ended there and every
 * sync failed. Proton's own clients answer each such call the same way (WebClients withApiHandlers.ts): show the
 * verification from the answer's Details, then retry THAT call with the x-pm-human-verification-token and -type
 * headers. Each 9001 gets its own verification, and a solved token answers only the request that asked for it.
 * (2.2.4 also sent a solved CAPTCHA token with the sign-in's next calls, reading Proton Bridge as doing so. Bridge
 * sends the 9001's own challenge token again, which an outside browser's answer makes valid (go-proton-api hv.go),
 * never a solved token; 2.2.5 sends none twice.)
 *
 * Shared by [AuthInterceptor], the sign-in screen and the sync:
 *  - the waiting answers ([addPending], [takePending]): each solved verification waits for the next request it
 *    answers, by method, path and account, and goes with that one request only. Answers for different requests wait
 *    side by side: a sign-in whose info step and sign-in step were both asked keeps each answer for its own request
 *    while its retry sends them in turn, instead of asking for the first one again.
 *  - [markRequired] and [isRequired]: a sync request of a signed-in account that got 9001 outside the sign-in screen
 *    marks the account, so its failed sync can say what happened and pause, instead of reporting a generic failure.
 *    A mark ages out after [REQUIRED_WINDOW_MS]; only a sign-in clears it (the notification and the pause follow the
 *    failures recorded per sync type: SyncUtils.noteVerificationFailure). A sign-in's own call (its screen's tag,
 *    [SignInOwner]) never marks: the screen answers it.
 *
 * The challenge token in a 9001 answer, and the solved token, are bearer credentials for the verification (an email
 * or SMS answer also holds the address or phone number): they are kept in memory only, and never logged.
 */
object HumanVerification {

    const val TOKEN_TYPE_CAPTCHA = "captcha"

    /** How long a mark counts: a sync that fails within it, and saw the 9001 itself, is a verification failure. */
    const val REQUIRED_WINDOW_MS = 30 * 60 * 1000L

    /**
     * What a sync that failed for a verification stores as its reason: the account card's failure dialog shows
     * R.string.error_verification_required for it (SyncNotificationHelper.friendlyMessageRes).
     */
    const val SYNC_FAILURE_REASON = "Human verification required (Code 9001)"

    /** The request a solved verification answers: its method and the end of its path. */
    data class Target(val method: String, val pathSuffix: String)

    /**
     * The sign-in screen a sign-in request belongs to, as a request tag of this type on every call of its sign-in
     * (ProtonApiClient: the info step, POST auth/v4, the second factor, and the user information, key salts and
     * addresses read after it; read by [AuthInterceptor] and TokenRefreshAuthenticator). Two sign-in screens at once
     * (one from Android's Settings, one from the launcher) then never send each other's answers.
     *
     * It also holds the screen's sign-in attempt ([session], 2.2.5): the Proton session a sign-in that got past the
     * password created. The sign-in's calls after the password go out with it (never refreshed: a 401 there starts the
     * sign-in over, TokenRefreshAuthenticator), and it is never in the app's session store under the account's name:
     * there, everything else that reads the account (its settings card, its syncs, a backup) took the half-finished
     * attempt for the account's own session, and a re-authentication backed out of at the second factor left the card
     * saying "authentication required" (the owner's device test, 2026-12-06). Memory only; [toString] never prints it.
     */
    class SignInOwner {
        /** The attempt this screen's sign-in calls go out with; null before the password step and once it is let go. */
        @Volatile
        var session: AccountSession? = null
            private set

        /** Holds [attempt] for this screen's next sign-in calls. */
        @Synchronized
        fun hold(attempt: AccountSession) {
            session = attempt
        }

        /** Lets the attempt go, returning it; null when none is held. */
        @Synchronized
        fun release(): AccountSession? = session.also { session = null }

        override fun toString() = "SignInOwner"
    }

    /**
     * The session a call goes out with (AuthInterceptor): a sign-in's call ([owner], its screen's tag) the screen's own
     * attempt only, or none; every other call the session of its account ([accountName], through [lookup]). A sign-in's
     * call never takes the account's session, which the sign-in replaces only once it finishes, and nothing else ever
     * takes the attempt. Only the sign-in's calls after the password use it: auth/v4/info and POST auth/v4 never carry
     * credentials at all, whatever the screen holds (AuthEndpointRules).
     */
    fun sessionOf(owner: SignInOwner?, accountName: String?, lookup: (String) -> AccountSession?): AccountSession? =
        if (owner != null) owner.session else accountName?.let(lookup)

    /** [request] as a [Target]: the call Proton asked a verification for, which the solved token then answers. */
    fun targetOf(request: Request) = Target(request.method, request.url.encodedPath)

    /**
     * A solved verification for [target], of [accountName] (null for a request that has no account yet: the sign-in),
     * sent with the token type [tokenType] (the method the page reported); for a sign-in request, of the screen
     * [owner] (null: any). A plain class: waiting answers are told apart by identity, and its toString never prints the
     * token.
     */
    class Pending(
        val token: String,
        val target: Target,
        val accountName: String?,
        val tokenType: String = TOKEN_TYPE_CAPTCHA,
        val owner: SignInOwner? = null,
    ) {
        override fun toString() =
            "Pending(${target.method} ${target.pathSuffix}, account=${accountName != null}, type=$tokenType)"
    }

    /**
     * The verification solved with [token] as [tokenType] for [target], the request that asked, of [accountName]; a
     * sign-in request's of the screen [owner].
     */
    fun solved(token: String, tokenType: String, target: Target, accountName: String?, owner: SignInOwner? = null): Pending =
        Pending(token, target, accountName, tokenType, owner)

    /** The solved verifications waiting for their request, oldest first. */
    private val pendings = ArrayList<Pending>()

    /** When each marked account last got a 9001 on a sync request. */
    private val markedAt = ConcurrentHashMap<String, Long>()

    /** True when [p] answers this request, of [accountName] and, for a sign-in request, of the screen [owner]. */
    fun answers(p: Pending, method: String, path: String, accountName: String?, owner: SignInOwner? = null): Boolean =
        method.equals(p.target.method, ignoreCase = true) && path.endsWith(p.target.pathSuffix) &&
            (p.accountName == null || p.accountName == accountName) &&
            (p.owner == null || p.owner === owner)

    /**
     * [p] waits for the next request it answers, in place of an older answer for the same request of the same account
     * and screen.
     */
    @Synchronized
    fun addPending(p: Pending) {
        pendings.removeAll { it.target == p.target && it.accountName == p.accountName && it.owner === p.owner }
        pendings.add(p)
    }

    /** The waiting answer for this request, taken so that it goes with exactly one request; null when none waits. */
    @Synchronized
    fun takePending(method: String, path: String, accountName: String?, owner: SignInOwner? = null): Pending? {
        val i = pendings.indexOfFirst { answers(it, method, path, accountName, owner) }
        return if (i < 0) null else pendings.removeAt(i)
    }

    /** Drops those of [owned] that still wait (by identity): the screen that set them closes or starts over. */
    @Synchronized
    fun dropPendings(owned: Collection<Pending>) {
        pendings.removeAll { waiting -> owned.any { it === waiting } }
    }

    /** How many answers wait (tests and the debug fixture's log). */
    @Synchronized
    fun waitingCount(): Int = pendings.size

    /** Drops every waiting answer (tests). */
    @Synchronized
    fun clearPendings() {
        pendings.clear()
    }

    /** True for Proton's "human verification required" answer: HTTP 422 with Code 9001. */
    fun isVerificationRequired(httpStatus: Int, errorBody: String?): Boolean =
        httpStatus == 422 && ProtonApiError.parse(errorBody)?.first == ProtonApiError.CODE_HUMAN_VERIFICATION

    /**
     * True when a 9001 on a request of this path marks its account. Not an invite email (mail/v4: the message and its
     * attachment): a refused invite is that invite's failure, reported as one, and must not pause every sync of the
     * account. Proton asking on everything (the customer's log) still marks through the contacts and calendar calls.
     */
    fun marksAccount(path: String): Boolean = !path.contains("/mail/v4/")

    /** Marks [accountName] (or renews its mark); true when it was not marked before. */
    fun markRequired(accountName: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        markedAt.put(accountName, nowMs) == null

    /**
     * True when a sync request of [accountName] got 9001 at or after [sinceMs] (a sync passes its own start: a 9001
     * an earlier sync saw does not make this one's unrelated failure a verification failure), and within [withinMs].
     * A stale mark is dropped.
     */
    fun isRequired(
        accountName: String,
        sinceMs: Long = 0L,
        withinMs: Long = REQUIRED_WINDOW_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val at = markedAt[accountName] ?: return false
        if (nowMs - at > withinMs) {
            markedAt.remove(accountName, at)
            return false
        }
        return at >= sinceMs
    }

    /** Drops the mark of [accountName]: after a sign-in that finished (the debug fixture's off and stop too). */
    fun clear(accountName: String) {
        markedAt.remove(accountName)
    }
}
