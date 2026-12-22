package me.proton.sync.api

/**
 * Proton's answers with HTTP 401 that are no session problem (2.2.10, found while checking B-111 on the test phones):
 * refreshing the session cannot change them, so TokenRefreshAuthenticator does not refresh for them. 2027 "Cannot edit
 * contact groups" is a free plan's answer to a new contact group (ContactsSyncAdapter.createMissingLabels): until 2.2.10
 * every upload of a contact in a group made on the phone refreshed the session's tokens for nothing and gave up after
 * the retry. Proton's web client refreshes at any 401 too, but never asks for a group on a free plan. Pure, so tested
 * without a device.
 */
internal object UnauthorizedCodes {

    /** How much of a 401's body is read for its Code: Proton's error bodies are a few hundred bytes. */
    const val PEEK_BYTES = 4096L

    /** "Cannot edit contact groups": the account's plan has no contact groups. */
    const val CANNOT_EDIT_CONTACT_GROUPS = 2027

    private val NOT_SESSION = setOf(CANNOT_EDIT_CONTACT_GROUPS)

    /** Whether a 401 whose body is [body] refuses the request itself, not the session. */
    fun refusesRequest(body: String?): Boolean {
        val code = ProtonApiError.parse(body)?.first ?: return false
        return code in NOT_SESSION
    }
}
