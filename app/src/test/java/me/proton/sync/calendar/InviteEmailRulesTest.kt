package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Two faults of the emails to guests (B-126, 2.2.11): one that failed was never sent again by itself, and changing only the
 * reminder or the colour of one occurrence of a meeting mailed every guest.
 */
class InviteEmailRulesTest {

    private val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n").lines()
            .filterNot { it.trim().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }
            .joinToString(" ") { it.substringBefore(" // ") }.replace(Regex("\\s+"), " ")
    }

    /** SHARED_COLUMNS of a weekly meeting and of one occurrence of it a calendar app made, everything else as it was. */
    private val series = listOf("Team", "Agenda", "Room 1", "1000", null, "P3600S", "0", "FREQ=WEEKLY", null, "20270101T090000Z", "Europe/Berlin", "1", "0")
    private val occurrence = listOf("Team", "Agenda", "Room 1", "5000", "8600", null, "0", null, null, null, "Europe/Berlin", "1", "0")
    private val guests = setOf("a@example.test", "b@example.test")

    private fun same(change: Pair<Int, String?>? = null, of: List<String?>? = series, moved: Boolean = false, now: Set<String> = guests, then: Set<String> = guests) =
        guestsSeeNoDifference(occurrence.toMutableList().also { if (change != null) it[change.first] = change.second }, of, moved, now, then)

    @Test
    fun `an occurrence that differs from its series in nothing a guest sees mails nobody`() {
        assertTrue("only its reminder, its colour or its times' form", same())
        // Busy or free is the organiser's own, no status is a confirmed one, no text an empty one.
        assertTrue(same(12 to "1"))
        assertTrue(same(11 to null))
        assertTrue(guestsSeeNoDifference(occurrence.toMutableList().also { it[1] = "" }, series.toMutableList().also { it[1] = null }, false, guests, guests))
        // Whatever a guest sees goes out as before.
        for (change in listOf(0 to "Team 2", 1 to "Other", 2 to "Room 2", 6 to "1", 10 to "Europe/London", 11 to "0")) assertFalse("$change", same(change))
        assertFalse("another time", same(moved = true))
        assertFalse("a guest more", same(now = guests + "c@example.test"))
        assertFalse("a guest fewer", same(now = setOf("a@example.test")))
        // Not known is told, as before.
        assertFalse("the series could not be read", same(of = null))
        assertFalse("its guests are not on the phone", same(then = emptySet()))
    }

    @Test
    fun `an email that failed is tried three times, then the event is named`() {
        assertNull("nothing failed", nextInviteStrike(0, failed = false))
        assertNull(nextInviteStrike(2, failed = false))
        assertEquals(1, nextInviteStrike(0, failed = true))
        assertEquals(2, nextInviteStrike(1, failed = true))
        assertEquals("the third is the last", 0, nextInviteStrike(2, failed = true))
        assertEquals(0, nextInviteStrike(7, failed = true))
    }

    @Test
    fun `the event waits while its emails do, and the next update mails the guests who got none`() {
        // The rule both uploads end by: while it waits, the row keeps its mark, so the next sync's update goes to them.
        for (end in listOf(body("private fun finishUpdateSuccess("), body("private suspend fun uploadCreateEvent("))) {
            assertTrue(end, Regex("if \\(!invitesWait\\([^)]*\\)\\) clearSentEdit\\(provider, account, androidEventId, row.asRead\\)").containsMatchIn(end))
        }
        val waits = body("private fun invitesWait(")
        assertTrue(waits, waits.contains("val strike = if (silent && prefs.contains(key) && !prefs.getStringSet(\"invite_failed_\$protonEventId\", null).isNullOrEmpty()) 0 else nextInviteStrike(prefs.getInt(key, 0), failed)"))
        // Sent, or given up: the count starts anew with the event's next change.
        assertTrue(waits, waits.contains("if (strike == null || strike == 0) prefs.edit().remove(key).apply()"))
        assertTrue(waits, waits.contains("R.string.notification_events_rejected_emails"))
        // An update whose emails broke off before any was tried still knows whom it owed one.
        val update = body("private fun sendUpdateInviteEmails(")
        assertTrue(update, update.substringAfter("} catch (e: Exception) {").contains(".putStringSet(\"invite_failed_\$protonEventId\", failed + plan.recipients.invitees + plan.recipients.updatees)"))
        // What such an update asks for: the guests who got nothing, and nobody else, as nothing of the event changed since.
        val next = planInviteRecipients(
            previous = guests, current = guests, own = emptySet(), prevSent = setOf("a@example.test"), prevFailed = setOf("b@example.test"),
            sendInvites = true, sendUpdates = true, sendCancellations = true, sharedChanged = false, onServer = guests
        )
        assertEquals(setOf("b@example.test"), next.invitees + next.updatees)
        assertEquals(emptySet<String>(), next.removed)
    }

    @Test
    fun `the plan of such an occurrence mails nobody, and its guests count as told`() {
        val plan = body("private fun planOverrideGuests(")
        assertTrue(plan, plan.contains("val recipients = if (emailed && !unseen) {"))
        assertTrue(plan, plan.contains("guestsSeeNoDifference("))
        val send = body("private fun sendCreateInvites(")
        assertTrue(send, send.contains("val needsInvite = if (nothingNew) emptySet() else allAttendeeEmails - prevSent + prevFailed"))
        // A create without an answer owes nobody anything then.
        assertTrue(body("private fun noteCreateSent(").contains("payload.overridePlan?.let { it.recipients.updatees.isEmpty() } != true"))
    }
}
