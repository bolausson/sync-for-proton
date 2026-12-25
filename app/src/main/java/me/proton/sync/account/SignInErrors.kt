package me.proton.sync.account

import android.content.Context
import me.proton.sync.R
import me.proton.sync.api.ProtonApiError
import me.proton.sync.api.SrpAuthHandler

/**
 * What the sign-in screen says when a sign-in step fails.
 *
 * The screen used to show the exception's own text, so a wrong password read
 * "Authentication failed: HTTP 422" and a dropped connection read "UnknownHostException: Unable to
 * resolve host ...", both in English whatever the phone's language. Each failure is now mapped to
 * a translated message by its typed fields ([SrpAuthHandler.AuthException.protonCode] and friends),
 * never by its text; the exception's message stays technical and goes to the log only.
 *
 * The codes mapped are the ones Proton's own sign-in handles (WebClients LoginForm.tsx for 8100
 * and 8002, LoginContainer.tsx for 10003, credentialsErrors.ts for 10406, the device limit, and for 2001
 * on the sign-in's own calls, a name Proton does not accept there, and 2011 there, an account that cannot
 * sign in here) plus 12087, a solved verification Proton did not accept, and 5003, a version of the app
 * Proton no longer takes (withApiHandlers.ts). 10408 and 10409 answer a poll the app never makes
 * (ProtonApiError), so they stay a generic refusal.
 * Where a refusal is for good (2011, 5003, an auth version this app has no password hash for), the message
 * says that trying again does not help, and what does (2.3.2, B-045); a 2011's has Proton's own words with it,
 * the only place that says why.
 * Any other refusal gets a generic message with the status and code appended, so a user reporting
 * it can still quote something useful.
 */
internal object SignInErrors {

    enum class Kind {
        WRONG_CREDENTIALS,
        USERNAME_REFUSED,
        ACCOUNT_REFUSED,
        OLD_ACCOUNT,
        APP_VERSION_REFUSED,
        VERIFICATION_REFUSED,
        ACCOUNT_DISABLED,
        SSO_ONLY,
        SESSION_LIMIT,
        UNTRUSTED_SERVER,
        SESSION_EXPIRED,
        NETWORK,
        PROTON_REFUSED,
        UNEXPECTED,
    }

    fun kindOf(e: Throwable): Kind = when (e) {
        is SrpAuthHandler.AuthException -> when {
            // First: a check that failed means the answer may not be Proton's, so its code means nothing.
            e.untrustedServer -> Kind.UNTRUSTED_SERVER
            e.protonCode == ProtonApiError.CODE_INVALID_LOGIN -> Kind.WRONG_CREDENTIALS
            // With HTTP 422 on the sign-in's own calls only (SrpAuthHandler.AuthException.signInCall): elsewhere 2001 is
            // any invalid value, not the name, and 2011 anything not allowed, not the account.
            e.signInCall && e.httpStatus == 422 && e.protonCode == ProtonApiError.CODE_INVALID_VALUE -> Kind.USERNAME_REFUSED
            e.signInCall && e.httpStatus == 422 && e.protonCode == ProtonApiError.CODE_NOT_ALLOWED -> Kind.ACCOUNT_REFUSED
            e.protonCode == ProtonApiError.CODE_APP_VERSION_REFUSED -> Kind.APP_VERSION_REFUSED
            e.protonCode == ProtonApiError.CODE_TOKEN_INVALID -> Kind.VERIFICATION_REFUSED
            e.protonCode == ProtonApiError.CODE_ACCOUNT_DISABLED -> Kind.ACCOUNT_DISABLED
            e.protonCode == ProtonApiError.CODE_SWITCH_TO_SSO -> Kind.SSO_ONLY
            // At any step and status: Proton's web sign-in shows it for a 422 at the password
            // step, the only place it can come from today.
            e.protonCode == ProtonApiError.CODE_SESSION_LIMIT_REACHED -> Kind.SESSION_LIMIT
            e.httpStatus == 401 -> Kind.SESSION_EXPIRED
            else -> Kind.PROTON_REFUSED
        }
        is SrpAuthHandler.OldAuthVersionException -> Kind.OLD_ACCOUNT
        is java.io.IOException -> Kind.NETWORK
        else -> Kind.UNEXPECTED
    }

    /**
     * `HTTP 422, code 2001`, `HTTP 503` or `code 2001` for a Proton refusal, or null when there is
     * nothing to quote. Appended to the generic message so a support request can name the cause.
     */
    fun supportCode(e: Throwable): String? {
        if (e !is SrpAuthHandler.AuthException) return null
        val parts = listOfNotNull(e.httpStatus?.let { "HTTP $it" }, e.protonCode?.let { "code $it" })
        return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    /** Proton's own words for the refusal [e] with [supportCode] after them, or that alone when it gave none. */
    internal fun protonAnswer(e: Throwable): String {
        val code = supportCode(e).orEmpty()
        val text = (e as? SrpAuthHandler.AuthException)?.protonText ?: return code
        return if (code.isEmpty()) text else "$text ($code)"
    }

    /**
     * True when Proton no longer accepts the session, so the sign-in has to start over.
     *
     * An [SrpAuthHandler.AuthException] that carries its status is judged by that status alone: its
     * message now holds Proton's Code and Error, where "401" can turn up inside an unrelated code
     * (24010) or text. Every other exception keeps the old match on its message.
     */
    fun isSessionExpired(e: Throwable): Boolean {
        if (e is SrpAuthHandler.AuthException && e.httpStatus != null) return e.httpStatus == 401
        val msg = e.message ?: ""
        return msg.contains("401") || msg.contains("Unauthorized") ||
            msg.contains("Invalid access token") || msg.contains("Expired access token")
    }

    /**
     * The translated text for [e]. In the two-factor step ([twoFactor]) a refusal or an unexpected
     * failure reads as a failed verification, as it always has, since the password was already accepted.
     */
    fun message(context: Context, e: Throwable, twoFactor: Boolean = false): String {
        val kind = kindOf(e)
        return when (kind) {
            Kind.WRONG_CREDENTIALS ->
                // At auth/v4/2fa, 8002 means the code was wrong, not the password.
                context.getString(if (twoFactor) R.string.error_2fa_failed else R.string.error_login_failed)
            Kind.USERNAME_REFUSED -> context.getString(R.string.error_login_username_refused)
            // Proton's own words with it: the only place that says why.
            Kind.ACCOUNT_REFUSED -> context.getString(R.string.error_login_account_refused) + "\n\n" +
                context.getString(R.string.error_login_proton_answer, protonAnswer(e))
            Kind.OLD_ACCOUNT -> context.getString(R.string.error_login_old_account)
            Kind.APP_VERSION_REFUSED -> context.getString(R.string.error_app_version)
            Kind.VERIFICATION_REFUSED -> context.getString(R.string.error_login_verification_refused)
            Kind.ACCOUNT_DISABLED -> context.getString(R.string.error_login_account_disabled)
            Kind.SSO_ONLY -> context.getString(R.string.error_login_sso_unsupported)
            Kind.SESSION_LIMIT -> context.getString(R.string.error_login_session_limit)
            Kind.UNTRUSTED_SERVER -> context.getString(R.string.error_login_untrusted_server)
            Kind.SESSION_EXPIRED -> context.getString(R.string.error_session_expired)
            Kind.NETWORK -> context.getString(R.string.error_network)
            Kind.PROTON_REFUSED -> {
                val text = context.getString(if (twoFactor) R.string.error_2fa_failed else R.string.error_login_proton_refused)
                supportCode(e)?.let { "$text ($it)" } ?: text
            }
            Kind.UNEXPECTED ->
                if (twoFactor) context.getString(R.string.error_2fa_failed)
                else context.getString(R.string.error_login_unexpected, e.javaClass.simpleName)
        }
    }
}
