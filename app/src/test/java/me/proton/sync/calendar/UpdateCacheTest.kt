package me.proton.sync.calendar

import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * An update after "Keep mine" reads the event from Proton instead of the mapping's cache, which still describes Proton's
 * copy from before the collision, and counts its SEQUENCE from Proton's when that is higher (UpdateCache, B-011, 2.2.10).
 * The cache used to send the lines Proton's parts held before the change that raised the prompt, so a video meeting added
 * on Proton web meanwhile was removed for good. Made-up ids only.
 */
class UpdateCacheTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n")
    }

    private fun usable(
        organizer: Int? = 1, keyPacket: Boolean = true, organizerLine: Boolean = true, lines: Boolean = true,
        keepMine: Boolean = false, recurrenceId: Boolean = true, current: Boolean = true
    ) = UpdateCache.usable(organizer, keyPacket, organizerLine, lines, keepMine, recurrenceId, current)

    @Test
    fun `the cache stands in for Proton's copy only while every value is known and the user did not answer Keep mine`() {
        assertTrue(usable())
        // After Keep mine the mapping still holds Proton's copy from before the collision: the update reads the event.
        assertFalse(usable(keepMine = true))
        // As before 2.2.10: an invitation, or any cached value not known, reads the event.
        assertFalse(usable(organizer = 0))
        assertFalse(usable(organizer = null))
        assertFalse(usable(keyPacket = false))
        assertFalse(usable(organizerLine = false))
        assertFalse(usable(lines = false))
        // A single edit nothing on the phone names, whose record cannot be turned back into a line (round 9, review finding
        // R9CAL-REV-2): only Proton's copy says which occurrence it is.
        assertFalse(usable(recurrenceId = false))
        // Round 11: an event whose newest version this run did not bring to the phone. From the cache its edit replaced
        // Proton's change without a question.
        assertFalse(usable(current = false))
    }

    @Test
    fun `Proton's copy is newer than the phone's by the time the download's own gate goes by`() {
        assertTrue(UpdateCache.newerOnProton(changeTime = 1_766_000_001, recorded = 1_766_000_000))
        assertFalse(UpdateCache.newerOnProton(changeTime = 1_766_000_000, recorded = 1_766_000_000))
        // The phone's own upload is the newest: its answer's time is the record.
        assertFalse(UpdateCache.newerOnProton(changeTime = 1_765_999_999, recorded = 1_766_000_000))
        // A copy without a time says nothing.
        assertFalse(UpdateCache.newerOnProton(changeTime = 0, recorded = 1_766_000_000))
    }

    @Test
    fun `a change that meets a newer copy is asked about, sent as this member's own part, or waits for that copy`() {
        for (givenUp in listOf(false, true)) {
            // A shared field or the guests changed on the phone: both sides changed the event, whatever else waits.
            assertEquals(UpdateCache.NewerCopy.ASK, UpdateCache.meets(ownPartOnly = false, occurrences = false, givenUp = givenUp))
            assertEquals(UpdateCache.NewerCopy.ASK, UpdateCache.meets(ownPartOnly = false, occurrences = true, givenUp = givenUp))
            // A reminder or a colour replaces nothing of it.
            assertEquals(UpdateCache.NewerCopy.OWN_PART, UpdateCache.meets(ownPartOnly = true, occurrences = false, givenUp = givenUp))
        }
        // An occurrence deleted on the phone is excluded from Proton's version once that is down, or cannot be saved.
        assertEquals(UpdateCache.NewerCopy.WAIT, UpdateCache.meets(ownPartOnly = true, occurrences = true, givenUp = false))
        assertEquals(UpdateCache.NewerCopy.STUCK, UpdateCache.meets(ownPartOnly = true, occurrences = true, givenUp = true))
        // No word of the reason picks a text of its own: the failure reads as an unexpected error, never as the connection's.
        for (retries in listOf(true, false)) {
            assertEquals(R.string.error_unexpected, SyncNotificationHelper.friendlyMessageRes(UpdateCache.STUCK_REASON, retries))
        }
    }

    @Test
    fun `an update counts from Proton's SEQUENCE when the read gave a higher one, never below the mapping's`() {
        // Proton web moved the event (its SEQUENCE 3 to 4) while the mapping kept 3: the update starts from 4.
        assertEquals(4, UpdateCache.sequenceBase(stored = 3, server = 4))
        assertEquals(3, UpdateCache.sequenceBase(stored = 3, server = 3))
        assertEquals(5, UpdateCache.sequenceBase(stored = 5, server = 2))
        // The cache stood in for the read: the mapping's.
        assertEquals(3, UpdateCache.sequenceBase(stored = 3, server = null))
    }

    @Test
    fun `the SEQUENCE is read from the signed part, nothing when it has none or no number`() {
        val signed = listOf("BEGIN:VCALENDAR", "BEGIN:VEVENT", "UID:made-up-uid", "SEQUENCE:7", "DTSTART:20261220T100000Z", "END:VEVENT")
        assertEquals(7, UpdateCache.signedSequence(signed.joinToString("\n")))
        assertEquals(7, UpdateCache.signedSequence(signed.joinToString("\r\n")))
        assertNull(UpdateCache.signedSequence(signed.filterNot { it.startsWith("SEQUENCE") }.joinToString("\n")))
        assertNull(UpdateCache.signedSequence("SEQUENCE:made-up"))
        assertNull(UpdateCache.signedSequence("SEQUENCE:-1"))
        assertNull(UpdateCache.signedSequence(""))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `the update's baseline uses the rule with the event's Keep mine answer, and the GET's SEQUENCE`() {
        val baseline = squash(code(body("private suspend fun resolveUpdateBaseline(")))
        assertTrue(baseline, baseline.contains(
            "val canUseCache = UpdateCache.usable( cachedIsOrganizer = existingMapping.cachedIsOrganizer, " +
                "sharedKeyPacketKnown = cachedSharedKeyPacket != null, " +
                "organizerLineKnown = existingMapping.cachedOrganizerLine != null, " +
                "carryOverKnown = EventCarryOver.of(existingMapping) != null, " +
                "keepMine = EventConflictGuard.isLocalWins(context, account.name, protonEventId), " +
                "recurrenceIdKnown = parts.recurrenceIdStr.isNotEmpty() || existingMapping.cachedRecurrenceId.isNullOrBlank(), " +
                // Round 11: found current by this run's download, not one an earlier run could not bring down, and no
                // update of it without an answer (SentUpdate).
                "current = existingMapping.syncTag != EventRetimePlanner.RETIME_TAG && existingMapping.updateSent == null && " +
                "runNotes?.isCurrent(existingMapping.protonCalendarId, protonEventId) != false )"
        ))
        assertTrue(baseline, baseline.contains("serverSequence = existingEvent?.let { extractEventCacheFields(it).sequence }"))
        val fields = squash(code(body("private fun extractEventCacheFields(")))
        assertTrue(fields, fields.contains("sequence = UpdateCache.signedSequence(type2Data)"))
        val update = squash(code(body("private suspend fun uploadUpdateEvent(")))
        assertTrue(update, update.contains(
            "val storedSequence = UpdateCache.sequenceBase(existingMapping.sequence, baseline.serverSequence)"
        ))
        // The SEQUENCE decision then compares with the GET's lines, Proton's current ones.
        assertTrue(update, update.contains("storedSequence = storedSequence, serverDtStart = serverDtStart,"))
        // Keep mine's own path: the download leaves the event alone until this upload, which then retires the marker.
        val collision = squash(code(body("private fun classifyLocalCollision(")))
        assertTrue(collision, collision.contains("if (EventConflictGuard.isLocalWins(context, account.name, event.id)) {"))
        assertTrue(squash(code(body("private fun finishUpdateSuccess("))).contains(
            "EventConflictGuard.clearLocalWins(context, account.name, protonEventId)"
        ))
    }
}
