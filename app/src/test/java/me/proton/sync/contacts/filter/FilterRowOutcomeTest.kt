package me.proton.sync.contacts.filter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-107 and B-049: what an approved filter removal does to a contact's phone row, and the guard that keeps a phone edit
 * from being deleted unsent.
 */
class FilterRowOutcomeTest {

    @Test
    fun `a deleted row is removed`() = assertEquals(FilterRowOutcome.REMOVED, filterRowOutcome(1, null))

    @Test
    fun `the delete count decides before the flag`() = assertEquals(FilterRowOutcome.REMOVED, filterRowOutcome(1, 1))

    @Test
    fun `a row already gone counts as removed`() = assertEquals(FilterRowOutcome.GONE, filterRowOutcome(0, null))

    @Test
    fun `a row with an unsent edit stays for the upload`() = assertEquals(FilterRowOutcome.EDITED, filterRowOutcome(0, 1))

    @Test
    fun `a clean row the delete missed stays and is reported`() = assertEquals(FilterRowOutcome.UNMATCHED, filterRowOutcome(0, 0))

    @Test
    fun `the removal deletes through the directory URI with the DIRTY guard in its selection`() {
        // A row URI (withAppendedId) makes ContactsProvider ignore the selection, and the guard would silently go.
        val adapter = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")
        val signature = "private suspend fun removeApprovedFilterContacts("
        assertTrue(adapter.contains(signature))
        val body = adapter.substringAfter(signature).substringBefore("\n    }\n")
        assertTrue(body, body.contains("SyncUtils.asCallerSyncAdapter(ContactsContract.RawContacts.CONTENT_URI, account)"))
        assertTrue(body, body.contains("DIRTY} = 0"))
        assertFalse(body, body.contains("withAppendedId"))
    }
}
