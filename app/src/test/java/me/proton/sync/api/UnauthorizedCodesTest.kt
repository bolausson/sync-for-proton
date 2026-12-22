package me.proton.sync.api

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A 401 that refuses the request itself is not refreshed for (2.2.10): Proton answers a free plan's new contact group
 * with HTTP 401 Code 2027 "Cannot edit contact groups" (seen for the test account on 2026-12-19), and until then every
 * upload of a contact in a group made on the phone refreshed the session for nothing.
 */
class UnauthorizedCodesTest {

    @Test
    fun `Code 2027 refuses the request, an expired session's 401 does not`() {
        assertTrue(UnauthorizedCodes.refusesRequest("""{"Code":2027,"Error":"Cannot edit contact groups","Details":{}}"""))
        assertFalse(UnauthorizedCodes.refusesRequest("""{"Code":401,"Error":"Invalid access token","Details":{}}"""))
        assertFalse(UnauthorizedCodes.refusesRequest(null))
        assertFalse(UnauthorizedCodes.refusesRequest(""))
        assertFalse(UnauthorizedCodes.refusesRequest("<html>Unauthorized</html>"))
        // A body cut short still gives its Code.
        assertTrue(UnauthorizedCodes.refusesRequest("""{"Code":2027,"Error":"Cannot edit con"""))
    }

    @Test
    fun `the authenticator asks before any refresh, and the upload asks for no other label after a refusal`() {
        val auth = File("src/main/java/me/proton/sync/api/TokenRefreshAuthenticator.kt").readText()
        val check = auth.indexOf("if (UnauthorizedCodes.refusesRequest(peeked)) {")
        assertTrue(check > 0)
        assertTrue(auth.indexOf("response.peekBody(UnauthorizedCodes.PEEK_BYTES)") in 1 until check)
        assertTrue(check < auth.indexOf("synchronized(lock) {"))
        val adapter = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText()
        val fn = adapter.substringAfter("private suspend fun createMissingLabels(").substringBefore("\n    }\n")
        assertTrue(fn.contains("if (catName in existingLabelNames || groups.labelsRefused) continue"))
        assertTrue(fn.contains("== UnauthorizedCodes.CANNOT_EDIT_CONTACT_GROUPS) {"))
        assertTrue(fn.contains("groups.labelsRefused = true"))
    }
}
