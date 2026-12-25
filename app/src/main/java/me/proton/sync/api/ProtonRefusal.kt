package me.proton.sync.api

/**
 * What a failed answer of Proton is about (2.3.2, B-045): one rule for the whole app, by Proton's Code, with the HTTP
 * status only where the Code says nothing.
 *
 * Proton's own clients go by the Code: go-proton-api (response.go) whatever the status, WebClients (withApiHandlers.ts)
 * after the 401, the 403 (for which it asks for the password) and the 429. This app asks for no password on a 403, so the
 * Code goes before that one too. Until 2.3.2 the app asked for HTTP 422 with a 9001, in three places of their own, and had no rule
 * for 5003 at all.
 *
 * Read by the human verification's mark ([AuthInterceptor], HumanVerification.markRequired), the lists a sync starts with,
 * its refused items (contacts.ContactUploadRefusals.isTransient and everything built on it, calendar.CalendarKeysFailure),
 * a refused refresh ([SessionRefusals.isRefusal]) and the end of a session ([SessionRevoker]). Which 401 is worth a refresh is another question ([UnauthorizedCodes]). Pure.
 */
internal enum class ProtonRefusal {
    /** Code 9001: the account has to answer a human verification first. */
    HUMAN_VERIFICATION,

    /**
     * Code 5003: Proton does not take the request from this version of the app. Any request while it takes none, which the
     * list a sync starts with meets first ([reason]); or one call it changed ("You need to update this app in order to
     * perform this operation", Drive SDK coreTypes.ts), so for a single item it is a refusal like any other.
     */
    APP_VERSION,

    /** HTTP 401 the refresh did not cure: the session. */
    SESSION,

    /** A timeout, too many requests, a server error: the moment. */
    PASSING,

    /** Anything else: the request itself. */
    REQUEST;

    companion object {
        /**
         * What the answer with the status [httpStatus] and Proton's Code [protonCode] (null: none read) is about. A 401 and a
         * 429 keep their meaning whatever the Code, as in WebClients, and so does the Code of one item inside an answer that
         * succeeded as a request.
         */
        fun of(httpStatus: Int, protonCode: Int?): ProtonRefusal = when {
            httpStatus in 200..299 -> REQUEST
            httpStatus == 401 -> SESSION
            httpStatus == 429 -> PASSING
            protonCode == ProtonApiError.CODE_HUMAN_VERIFICATION -> HUMAN_VERIFICATION
            protonCode == ProtonApiError.CODE_APP_VERSION_REFUSED -> APP_VERSION
            httpStatus == 408 || httpStatus >= 500 -> PASSING
            else -> REQUEST
        }

        /** What [reason] adds for a refused app version: such a run fails hard and shows R.string.error_app_version. */
        const val APP_VERSION_REASON = "app version refused, Code 5003"

        /** The answer as the reason of a run it ended (its list, a refresh): the status, and a refused app version. */
        fun reason(httpStatus: Int, protonCode: Int?): String =
            "HTTP $httpStatus" + if (of(httpStatus, protonCode) == APP_VERSION) " ($APP_VERSION_REASON)" else ""
    }
}
