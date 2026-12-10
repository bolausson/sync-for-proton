package me.proton.sync.contacts

import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B-019: contact failures that passed without a reason now record their HTTP status, which picks the text shown. */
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
