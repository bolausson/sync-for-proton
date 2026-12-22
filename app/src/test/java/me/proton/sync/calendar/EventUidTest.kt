package me.proton.sync.calendar

import me.proton.sync.SyncConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-033 (2.2.10, the owner's yes of 2026-12-18): a new event's UID longer than Proton keeps is cut as Proton's own clients
 * cut it, keeping its LAST 191 characters (WebClients packages/calendar/helper.ts getSupportedUID), where the app kept the
 * first 191 through 2.2.9 and an event that reached Proton both ways was stored under two UIDs. Events already on Proton
 * keep the UID Proton stores. Made-up UIDs only.
 */
class EventUidTest {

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

    @Test
    fun `a short UID is kept, a long one keeps its last 191 characters as Proton's getSupportedUID does`() {
        // The cases of WebClients packages/calendar/tests/helper.spec.ts (getSupportedUID), with a made-up domain.
        val short = "stmyce9lb3ef@example.test"
        assertSame(short, EventUid.supported(short))
        val digits = "1234567890".repeat(21)
        val long = "$digits@example.test"
        assertEquals(223, long.length)
        val cut = EventUid.supported(long)
        assertEquals(SyncConstants.MAX_UID_LENGTH, cut.length)
        assertEquals(long.substring(long.length - 191), cut)
        assertTrue(cut.endsWith("@example.test"))
        assertTrue(cut.startsWith("34567890"))
        // Through 2.2.9 the app kept the start, and lost the domain that tells the events apart.
        assertFalse(long.take(191) == cut)
    }

    @Test
    fun `191 characters stay whole, 192 lose their first, and the app's own UIDs are never touched`() {
        val exactly = "a".repeat(178) + "@example.test"
        assertEquals(191, exactly.length)
        assertEquals(exactly, EventUid.supported(exactly))
        val one = "b$exactly"
        assertEquals(exactly, EventUid.supported(one))
        val own = "${java.util.UUID.randomUUID()}@proton.me"
        assertEquals(46, own.length)
        assertEquals(own, EventUid.supported(own))
        assertEquals("", EventUid.supported(""))
    }

    @Test
    fun `the cut counts UTF-16 units, as JavaScript's substring does`() {
        val emoji = "\uD83D\uDE00"
        val uid = emoji.repeat(100) + "@example.test"
        assertEquals(213, uid.length)
        val cut = EventUid.supported(uid)
        assertEquals(191, cut.length)
        assertEquals(uid.substring(uid.length - 191), cut)
    }

    @Test
    fun `a new occurrence goes up under its series' stored UID, else the series row's`() {
        assertEquals("series-stored@example.test", EventUid.ofOccurrence("series-row@example.test", "series-stored@example.test"))
        assertEquals("series-row@example.test", EventUid.ofOccurrence("series-row@example.test", null))
        assertEquals("series-row@example.test", EventUid.ofOccurrence("series-row@example.test", "  "))
        // A series uploaded by 2.2.9 whose UID write-back failed: Proton holds its first 191, the row the whole UID.
        val whole = "x".repeat(150) + "y".repeat(60) + "@example.test"
        val stored = whole.take(191)
        assertEquals(stored, EventUid.ofOccurrence(EventUid.supported(whole), stored))
    }

    @Test
    fun `a new event's own UID and its series' UID are cut from the end, and an update keeps Proton's`() {
        val read = squash(code(body("private fun readEventRow(")))
        assertTrue(read, read.contains("var uid2445 = EventUid.supported(cursor.getString(7) ?: \"\${java.util.UUID.randomUUID()}@proton.me\")"))
        assertTrue(read, read.contains("uid2445 = EventUid.supported(parentUid)"))
        assertFalse(read, read.contains(".take(SyncConstants.MAX_UID_LENGTH)"))
        // One cut from the start is left: a deleted event's cancellation for a mapping that cached no UID (before 1.3.83).
        assertEquals(1, Regex(Regex.escape(".take(SyncConstants.MAX_UID_LENGTH)")).findAll(code(adapter)).count())
        assertTrue(squash(code(body("private fun storedEventUid("))).contains("(parentUid ?: own)?.take(SyncConstants.MAX_UID_LENGTH)"))
        // The update sends Proton's UID whenever it is known: the mapping's cached one, or the event's as its GET answers.
        val update = squash(code(body("private suspend fun uploadUpdateEvent(")))
        assertTrue(update, update.contains("val serverUid = authoritativeUid val updateUid = serverUid ?: uid2445"))
        assertTrue(squash(code(body("private suspend fun resolveUpdateBaseline("))).contains("authoritativeUid = existingMapping.cachedUid"))
        // A create records what it sent, and writes it back to the row.
        assertTrue(squash(code(body("private fun buildCreatedMapping("))).contains("cachedUid = uid2445,"))
    }

    @Test
    fun `a new occurrence takes its series' stored UID before the parts and the guests' tokens are built`() {
        val modified = squash(code(body("private suspend fun uploadModifiedEvent(")))
        val held = modified.indexOf("uploadHold(account, uploadContext, existingMapping, seriesMapping, androidEventId, syncResult)?.let { return it }")
        val series = modified.indexOf("seriesUid(row, seriesMapping)")
        assertTrue(modified, held >= 0 && series > held)
        assertTrue(modified, series < modified.indexOf("val parts = buildIcalParts("))
        assertTrue(modified, series < modified.indexOf("buildAttendeeIcs(row.uid2445,"))
        val take = squash(code(body("private fun seriesUid(")))
        assertTrue(take, take.contains("if (seriesMapping == null || row.originalId == null) return"))
        assertTrue(take, take.contains("val uid = EventUid.ofOccurrence(row.uid2445, seriesMapping.cachedUid)"))
        assertFalse(adapter.contains("suspend fun seriesUid("))
    }

    @Test
    fun `an update's guests' tokens and emails carry the UID the update sends, not the row's`() {
        // An event 2.2.9 created whose UID write-back failed: Proton stores the first 191, the row keeps the whole UID,
        // which the new cut makes its last 191. A guest's token under each is another guest to Proton.
        val whole = "x".repeat(150) + "y".repeat(60) + "@example.test"
        val stored = whole.take(191)
        val cut = EventUid.supported(whole)
        assertFalse(stored == cut)
        assertFalse(attendeeToken(stored, "guest@example.test") == attendeeToken(cut, "guest@example.test"))

        val update = squash(code(body("private suspend fun uploadUpdateEvent(")))
        val chosen = update.indexOf("val updateUid = serverUid ?: uid2445")
        val planned = update.indexOf("val guestPlan = planUpdateGuests(")
        val aligned = update.indexOf("val updateAttendeeIcs = attendeeIcsUnder(androidEventId, updateUid, row, attendees, organizerInfo, attendeeIcs)")
        // After the guests are planned, whose matching of Proton's tokens tries the row's UID as well as the update's, and
        // before the parts are built; the emails read the row's UID after the upload (updateInviteEvent).
        assertTrue(update, chosen >= 0 && planned > chosen && aligned > planned)
        assertTrue(update, aligned < update.indexOf("val updateSyncOp = buildUpdateSyncOp("))
        assertTrue(update, update.contains("attendeeIcs = updateAttendeeIcs,"))
        assertFalse(update, update.contains("attendeeIcs = attendeeIcs,"))
        val under = squash(code(body("private fun attendeeIcsUnder(")))
        assertTrue(under, under.contains("if (row.uid2445 == updateUid) return built"))
        assertTrue(under, under.contains(
            "row.uid2445 = updateUid return buildAttendeeIcs(updateUid, attendees, keepRoles = !organizerInfo.organizerIsUser)"
        ))
        // The emails and the queued cancellations read the row's UID, which is the update's by then.
        val invite = squash(code(body("private fun updateInviteEvent(")))
        assertTrue(invite, invite.contains("uid = row.uid2445,"))
        assertTrue(invite, invite.contains("attendees = inviteAttendeesFor(attendees, row.uid2445, plan),"))
        // A create keeps the row's own (cut) UID: the tokens are built from it in uploadModifiedEvent.
        assertTrue(squash(code(body("private suspend fun uploadModifiedEvent("))).contains(
            "val attendeeIcs = buildAttendeeIcs(row.uid2445, attendees, keepRoles = !organizerInfo.organizerIsUser)"
        ))
    }

    @Test
    fun `the new-event holds compare rows that never reached Proton by the new event's cut`() {
        val rules = File("src/main/java/me/proton/sync/calendar/NewEventHoldRules.kt").readText()
        assertTrue(rules.contains("private fun uidKey(uid: String?): String? = uid?.takeIf { it.isNotBlank() }?.let { EventUid.supported(it) }"))
        assertFalse(rules.contains("take(SyncConstants.MAX_UID_LENGTH)"))
    }
}
