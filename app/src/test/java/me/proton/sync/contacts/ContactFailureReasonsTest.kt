package me.proton.sync.contacts

import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-019: contact failures that passed without a reason now record their HTTP status, which picks the text shown. And since
 * the review of round 10 (R10-REV-6) a contact the download could not bring fails the run, where it was only logged.
 */
class ContactFailureReasonsTest {

    @Test
    fun `contact failures name their HTTP status`() {
        assertEquals(R.string.error_server_error, SyncNotificationHelper.friendlyMessageRes("Could not send an edited contact to Proton: HTTP 503", true))
        assertEquals(R.string.error_server_error, SyncNotificationHelper.friendlyMessageRes("Failed to fetch contacts from server: HTTP 502", true))
        assertEquals(R.string.error_server_error, SyncNotificationHelper.friendlyMessageRes("Proton's copy of contact c-1 could not be read (HTTP 500)", true))
        assertEquals(R.string.error_too_many_requests, SyncNotificationHelper.friendlyMessageRes("Could not send 3 new contact(s) to Proton: HTTP 429", true))
        assertEquals(R.string.error_server_error, SyncNotificationHelper.friendlyMessageRes("Could not send an edited contact to Proton: HTTP 408", true))
        assertEquals(R.string.error_server_error_tap_sync, SyncNotificationHelper.friendlyMessageRes("Failed to fetch contacts from server: HTTP 408", false))
    }

    @Test
    fun `a contact that did not come down fails the run, once, with the first reason`() {
        val notes = ContactsRunNotes(emptyList())
        assertNull(notes.downloadFailure)
        val died = android.os.DeadObjectException()
        notes.downloadFailed("Failed to fetch contacts from server: HTTP 503")
        notes.downloadFailed("A contact from Proton could not be written to this phone", died)
        assertEquals("Failed to fetch contacts from server: HTTP 503", notes.downloadFailure?.reason)
        assertNull(notes.downloadFailure?.cause)
        // The texts it picks: the list read's own, and the unexpected error's, which is there already. No keyword of
        // another text is in the internal one.
        assertEquals(R.string.error_server_error, SyncNotificationHelper.friendlyMessageRes("Failed to fetch contacts from server: HTTP 503", true))
        assertEquals(R.string.error_too_many_requests, SyncNotificationHelper.friendlyMessageRes("Failed to fetch contacts from server: HTTP 429", true))
        assertEquals(R.string.error_unexpected, SyncNotificationHelper.friendlyMessageRes("A contact from Proton could not be written to this phone", true))
    }

    @Test
    fun `an answer about the connection or the session is reported, one about the contact only logged`() {
        val src = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")
        fun body(signature: String): String {
            assertTrue(signature, src.contains(signature))
            return src.substringAfter(signature).substringBefore("\n    }\n").lines()
                .filterNot { it.trim().startsWith("//") }.joinToString(" ").replace(Regex("\\s+"), " ")
        }
        assertTrue(body("private suspend fun fetchContactDetail(").contains("if (!response.isSuccessful) noteNotFetched(contactId, response)"))
        val note = body("private fun noteNotFetched(")
        // Not found (deleted on Proton since the list was read) and a refusal of the contact itself are neither: isTransient.
        assertTrue(note, note.contains(
            "if (ContactUploadRefusals.isTransient(code, error?.first)) { " +
                "runNotes?.downloadFailed(if (code == 401) null else \"Failed to fetch contacts from server: HTTP \$code\") }"
        ))
        for (code in listOf(404, 400, 422)) assertFalse("$code", ContactUploadRefusals.isTransient(code, 2501))
        for (code in listOf(401, 408, 429, 500, 503)) assertTrue("$code", ContactUploadRefusals.isTransient(code, null))
        assertTrue("a human verification", ContactUploadRefusals.isTransient(422, 9001))
        // Both reads of single contacts go through it, and it is settled once the pass is over, a stopped one too.
        assertEquals(2, Regex("= fetchContactDetail\\(").findAll(src).count())
        val apply = body("private suspend fun applyFetchedContacts(")
        assertTrue(apply, apply.trimEnd().endsWith("} reportDownloadFailure(parentAccountName, syncResult) return synced"))
        val report = body("private fun reportDownloadFailure(")
        assertTrue(report, report.contains("val failure = runNotes?.downloadFailure ?: return syncResult.stats.numIoExceptions++ if (failure.reason != null) SyncUtils.recordSwallowedFailure("))
    }

    @Test
    fun `the branches record them`() {
        val src = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText()
        for (text in listOf(
            "Could not send an edited contact to Proton: HTTP ",
            "new contact(s) to Proton: HTTP ",
            "Failed to fetch contacts from server: HTTP ",
            "recordSwallowedFailure(\"contacts\", parentAccountName, e.message, e)",
        )) assertTrue(text, src.contains(text))
    }
}
