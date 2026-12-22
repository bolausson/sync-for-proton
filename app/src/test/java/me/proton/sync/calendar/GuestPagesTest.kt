package me.proton.sync.calendar

import android.provider.CalendarContract.Attendees
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-015 (2.2.10): the download and the optional guest-status check read every page of Proton's guest list, as the upload
 * and the app's own answer have since 1.10.69. Until then a guest past the first page got the PARTSTAT the encrypted card
 * was created with, never their answer, and the check matched a row only by its exact address under Proton's UID. Made-up
 * addresses only.
 */
class GuestPagesTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val UID = "b015-uid@example.test"
        const val PLAIN = "guest.one@example.test"
        const val SECOND = "guest.two@example.test"
        // Proton web tokenises a Gmail address by its canonical form (no dots, no +tag): a made-up one.
        const val DOTTED = "first.last+tag@gmail.com"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n")
    }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    // ---- The download ------------------------------------------------------------------------------------------------

    @Test
    fun `a complete list is Proton's answers as they are`() {
        val server = mapOf(attendeeToken(UID, PLAIN) to PROTON_STATUS_ACCEPTED)
        assertEquals(server, downloadStatusesByToken(server, true, listOf(PLAIN to Attendees.ATTENDEE_STATUS_DECLINED), listOf(UID)))
        assertEquals(server, downloadStatusesByToken(server, false, emptyList(), listOf(UID)))
    }

    @Test
    fun `with a page unread, a guest no read token names keeps the phone's answer, under every token it may have`() {
        // PLAIN is on the page that was read; SECOND and DOTTED were on the page that could not be.
        val server = mapOf(attendeeToken(UID, PLAIN) to PROTON_STATUS_DECLINED)
        val local = listOf(
            PLAIN to Attendees.ATTENDEE_STATUS_ACCEPTED,
            SECOND to Attendees.ATTENDEE_STATUS_TENTATIVE,
            DOTTED to Attendees.ATTENDEE_STATUS_ACCEPTED
        )
        val out = downloadStatusesByToken(server, false, local, listOf(UID))
        // Proton's own answer wins wherever a page that was read has it.
        assertEquals(PROTON_STATUS_DECLINED, out[attendeeToken(UID, PLAIN)])
        assertEquals(PROTON_STATUS_TENTATIVE, out[attendeeToken(UID, SECOND)])
        // Under the exact address and under Proton web's canonical form, so the card's own token finds it either way.
        assertEquals(PROTON_STATUS_ACCEPTED, out[attendeeToken(UID, DOTTED)])
        assertEquals(PROTON_STATUS_ACCEPTED, out[attendeeToken(UID, "firstlast@gmail.com")])
        // A guest the phone has no answer for keeps "needs action", which the mapper shows as invited.
        val none = downloadStatusesByToken(emptyMap(), false, listOf(SECOND to Attendees.ATTENDEE_STATUS_NONE), listOf(UID))
        assertEquals(PROTON_STATUS_NEEDS_ACTION, none[attendeeToken(UID, SECOND)])
    }

    @Test
    fun `the download reads every page and keeps the phone's answers only for a list it could not read whole`() {
        val write = squash(body("private fun writeFetchedEventRows("))
        assertTrue(write, write.contains(
            "val attendeeStatusByToken = downloadStatusesOf(provider, account, calInfo, event, vEvent, effectiveExistingId)"
        ))
        assertFalse(write, write.contains("event.effectiveAttendees ?.associate"))
        val statuses = squash(body("private fun downloadStatusesOf("))
        assertTrue(statuses, statuses.contains("val (list, complete) = allAttendeesOf(account, calInfo.id, event) ?: return emptyMap()"))
        assertTrue(statuses, statuses.contains("if (complete || existingRowId == null) return server"))
        assertTrue(statuses, statuses.contains("val local = readAttendeesOrNull(provider, existingRowId) ?: return server"))
        // Blocking, as allAttendeesOf is everywhere: no suspension point added to the big download functions.
        assertFalse(adapter.contains("suspend fun downloadStatusesOf("))
        // Whether Proton lists guests at all still comes from the first page, which is never empty when it does.
        assertTrue(write, write.contains("protonHasAttendees = !event.effectiveAttendees.isNullOrEmpty(),"))
    }

    // ---- The guest-status check --------------------------------------------------------------------------------------

    @Test
    fun `the check brings each differing answer down, matching rows by every token Proton may hold`() {
        val statusByToken = mapOf(
            attendeeToken(UID, PLAIN) to PROTON_STATUS_ACCEPTED,
            attendeeToken(UID, SECOND) to PROTON_STATUS_TENTATIVE,
            // Proton web's token of DOTTED: its canonical address.
            attendeeToken(UID, "firstlast@gmail.com") to PROTON_STATUS_DECLINED
        )
        val changes = polledStatusChanges(
            listOf(PLAIN, SECOND, DOTTED, "nobody@example.test"),
            listOf(Attendees.ATTENDEE_STATUS_INVITED, Attendees.ATTENDEE_STATUS_TENTATIVE, Attendees.ATTENDEE_STATUS_INVITED, Attendees.ATTENDEE_STATUS_INVITED),
            statusByToken,
            listOf(UID)
        )
        // SECOND already agrees; nobody@ is not on Proton's list and is left.
        assertEquals(listOf(0 to Attendees.ATTENDEE_STATUS_ACCEPTED, 2 to Attendees.ATTENDEE_STATUS_DECLINED), changes)
    }

    @Test
    fun `the check never takes another row's exact token for a row's canonical one`() {
        // Both name+tag and name are guests: the canonical form of the first is the second's exact address.
        val plus = "first.last+tag@gmail.com"
        val bare = "firstlast@gmail.com"
        val statusByToken = mapOf(attendeeToken(UID, bare) to PROTON_STATUS_ACCEPTED)
        val changes = polledStatusChanges(listOf(plus, bare),
            listOf(Attendees.ATTENDEE_STATUS_INVITED, Attendees.ATTENDEE_STATUS_INVITED), statusByToken, listOf(UID))
        assertEquals(listOf(1 to Attendees.ATTENDEE_STATUS_ACCEPTED), changes)
    }

    @Test
    fun `the check reads every page, off the suspend function, and logs no address`() {
        val check = squash(body("private suspend fun checkAttendeeStatusChanges("))
        assertTrue(check, check.contains("updatedCount += pollGuestStatuses(provider, account, calInfo, mapping, protonEvent)"))
        // Dirty rows are still left out: the user's own answer may not have gone up yet.
        assertTrue(check, check.contains("if (c.moveToFirst() && c.getInt(0) == 1 && c.getInt(1) == 0) {"))
        val poll = squash(body("private fun pollGuestStatuses("))
        assertTrue(poll, poll.contains("val (attendees, _) = allAttendeesOf(account, calInfo.id, protonEvent) ?: return 0"))
        assertTrue(poll, poll.contains("polledStatusChanges(emails, statuses, statusByToken, uids)"))
        assertTrue(poll, poll.contains("val uids = listOfNotNull(protonEvent.uid, mapping.cachedUid)"))
        assertFalse(poll, poll.contains("\$email"))
        assertFalse(poll, poll.contains("SELF_ATTENDEE_STATUS,"))
    }
}
