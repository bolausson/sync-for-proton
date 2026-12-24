package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The upload's two settle decisions.
 *
 * Both fail silently when they are wrong, so these tests exist to make the failure loud. The
 * response shapes below are the real ones: an events/sync body is a Map the gson converter hands
 * back untyped, so every nested lookup can miss and every number arrives as a Double.
 */
class UploadSettleDecisionsTest {

    private fun body(event: Map<String, Any>?): Map<String, Any> {
        val response = mutableMapOf<String, Any>("Code" to 1000.0)
        if (event != null) response["Event"] = event
        return mapOf("Responses" to listOf(mapOf("Response" to response)))
    }

    // ---- serverLastEditTime ----

    @Test
    fun `reads the server's stamp from a real response shape`() {
        // The value observed on the S23 on 2026-09-21.
        assertEquals(1789996039L, serverLastEditTime(body(mapOf("ID" to "abc", "LastEditTime" to 1789996039.0))))
    }

    @Test
    fun `a gson Double is not thrown away`() {
        // The whole point: gson deserialises a JSON number into Double when the target type is Any.
        // Reading it as Long only would have returned null for every real response, and every upload
        // would have gone on stamping the phone's clock while the log claimed the fix was live.
        val asDouble = serverLastEditTime(body(mapOf("LastEditTime" to 1789996039.0)))
        val asLong = serverLastEditTime(body(mapOf("LastEditTime" to 1789996039L)))
        val asInt = serverLastEditTime(body(mapOf("LastEditTime" to 1789996039)))
        assertEquals(1789996039L, asDouble)
        assertEquals(asDouble, asLong)
        assertEquals(asDouble, asInt)
    }

    @Test
    fun `null at every level rather than an exception`() {
        // Each of these is a shape the server could answer with, and any one of them throwing would
        // fail an upload that actually succeeded.
        assertNull(serverLastEditTime(null))
        assertNull(serverLastEditTime(emptyMap()))
        assertNull(serverLastEditTime(mapOf("Responses" to emptyList<Any>())))
        assertNull(serverLastEditTime(mapOf("Responses" to "not a list")))
        assertNull(serverLastEditTime(mapOf("Responses" to listOf(emptyMap<String, Any>()))))
        assertNull(serverLastEditTime(body(null)))
        assertNull(serverLastEditTime(body(mapOf("ID" to "abc"))))
    }

    @Test
    fun `a LastEditTime that is not a number is not forced into one`() {
        // A string here would mean the API changed shape. Keeping the last time of Proton's the mapping
        // knew (uploadStamp) is better than parsing something we do not understand.
        assertNull(serverLastEditTime(body(mapOf("LastEditTime" to "1789996039"))))
        assertNull(serverLastEditTime(body(mapOf("LastEditTime" to true))))
    }

    @Test
    fun `only the first operation is read`() {
        // Every caller sends exactly one operation per request, so the first Response is the one that
        // describes the event just written. A second entry must not be able to change the answer.
        val two = mapOf(
            "Responses" to listOf(
                mapOf("Response" to mapOf("Event" to mapOf("LastEditTime" to 111.0))),
                mapOf("Response" to mapOf("Event" to mapOf("LastEditTime" to 999.0)))
            )
        )
        assertEquals(111L, serverLastEditTime(two))
    }

    // ---- uploadStamp ----

    @Test
    fun `an upload stamps Proton's own time, whatever the mapping held`() {
        assertEquals(1789996039L, uploadStamp(answered = 1789996039L, recorded = 1789990000L))
        assertEquals(1789996039L, uploadStamp(answered = 1789996039L, recorded = null))
        // A stamp some older version took from a phone clock ahead of Proton comes back to Proton's time.
        assertEquals(1789996039L, uploadStamp(answered = 1789996039L, recorded = 1799990000L))
    }

    @Test
    fun `an answer without a time keeps the last one known of Proton's, never the phone's clock`() {
        // The next sync then finds Proton's copy newer and reads the event once more, which hides nothing.
        assertEquals(1789990000L, uploadStamp(answered = null, recorded = 1789990000L))
        // Never the repair's mark (0), which would hold the event's next edit until a download has written it: neither for
        // an event just created nor for one uploaded over the mark ("Keep mine").
        assertEquals(RepairHold.RESET_STAMP + 1, uploadStamp(answered = null, recorded = null))
        assertEquals(RepairHold.RESET_STAMP + 1, uploadStamp(answered = null, recorded = RepairHold.RESET_STAMP))
        assertFalse(RepairHold.waitsForDownload(uploadStamp(null, null), keepMine = false))
    }

    @Test
    fun `both uploads stamp their mapping by it`() {
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")
        val updated = adapter.substringAfter("private fun buildUpdatedMapping(").substringBefore("\n    }\n")
        assertTrue(updated.contains("lastModified = uploadStamp(serverLastEditTime, existingMapping.lastModified),"))
        val created = adapter.substringAfter("private fun buildCreatedMapping(").substringBefore("\n    }\n")
        assertTrue(created.contains("lastModified = uploadStamp(serverLastEditTime, recorded = null),"))
        // No mapping takes the phone's clock, in its seconds, any more.
        assertFalse(adapter.contains("?: (System.currentTimeMillis() / 1000)"))
    }

    // ---- answerTime ----

    @Test
    fun `an answer is given at Proton's time, whatever the phone's clock says`() {
        val now = 1_766_300_000L
        assertEquals(now, answerTime(serverSeconds = now, phoneSeconds = now - 3_600, stored = null))
        assertEquals(now, answerTime(serverSeconds = now, phoneSeconds = now + 3_600, stored = null))
        // Without Proton's Date the phone's clock, as before.
        assertEquals(now - 3_600, answerTime(serverSeconds = null, phoneSeconds = now - 3_600, stored = null))
        assertEquals(now, answerTime(serverSeconds = null, phoneSeconds = now, stored = 0))
    }

    @Test
    fun `and always later than the answer Proton has, which an open copy elsewhere otherwise keeps`() {
        val now = 1_766_300_000L
        /** WebClients upsertCalendarEventStoreRecord: the answer an open Proton web tab goes on showing. */
        fun shownOnWeb(old: Long?, new: Long) = if ((old ?: 0L) == 0L || (old ?: 0L) < new) "new" else "old"
        // The phone runs an hour behind, and the older answer was given on Proton web ten minutes ago.
        val given = now - 600
        assertEquals("old", shownOnWeb(given, now - 3_600))
        for (server in listOf<Long?>(null, now)) {
            val sent = answerTime(serverSeconds = server, phoneSeconds = now - 3_600, stored = given)
            assertEquals("new", shownOnWeb(given, sent))
        }
        // Without Proton's Date, one second after the stored answer: the smallest time that shows.
        assertEquals(given + 1, answerTime(serverSeconds = null, phoneSeconds = now - 3_600, stored = given))
        // The stored one is from a clock ahead of Proton's, a phone's before round 11 say.
        assertEquals(now + 7_201, answerTime(serverSeconds = now, phoneSeconds = now, stored = now + 7_200))
        assertEquals("old", shownOnWeb(now + 7_200, now))
        // Two answers within one second.
        assertEquals(now + 1, answerTime(serverSeconds = now, phoneSeconds = now, stored = now))
    }

    @Test
    fun `the stored answer's time and Proton's clock come from the read the answer is made after`() {
        val attendee = com.google.gson.Gson().fromJson(
            "{\"ID\":\"made-up\",\"Token\":\"t\",\"Status\":3,\"UpdateTime\":1766300000}", me.proton.sync.api.models.EventAttendee::class.java
        )
        assertEquals(1_766_300_000L, attendee.updateTime)
        for (none in listOf("{\"ID\":\"a\",\"Token\":\"t\",\"Status\":0,\"UpdateTime\":null}", "{\"ID\":\"a\",\"Token\":\"t\",\"Status\":0}")) {
            assertNull(com.google.gson.Gson().fromJson(none, me.proton.sync.api.models.EventAttendee::class.java).updateTime)
        }
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(adapter.contains("serverSeconds = eventDetailResponse.headers().getDate(\"Date\")?.let { it.time / 1000 }"))
        assertTrue(adapter.contains("val stored = protonAttendees.firstOrNull { it.id == matchedAttendeeId }"))
        assertTrue(adapter.contains("val answeredAt = answerTime(serverSeconds, phoneSeconds, stored?.updateTime)"))
        assertTrue(adapter.contains("\"UpdateTime\" to answeredAt"))
        assertFalse(adapter.contains("\"UpdateTime\" to (System.currentTimeMillis()"))
        assertTrue(adapter.contains("serverSeconds = baseline.serverSeconds,"))
    }

    // ---- answerGoes ----

    @Test
    fun `an invitation's upload never takes an answer back, nor repeats the one Proton has`() {
        // Accepted in Proton Mail, which the phone was not told; a reminder is changed on the phone.
        val unanswered = androidToProtonStatus(android.provider.CalendarContract.Attendees.ATTENDEE_STATUS_INVITED)
        assertEquals(PROTON_STATUS_NEEDS_ACTION, unanswered)
        assertFalse(answerGoes(unanswered, PROTON_STATUS_ACCEPTED))
        assertFalse(answerGoes(unanswered, PROTON_STATUS_NEEDS_ACTION))
        assertFalse(answerGoes(unanswered, null))
        // The same answer on both sides: only its time would change.
        assertFalse(answerGoes(PROTON_STATUS_DECLINED, PROTON_STATUS_DECLINED))
        // An answer given on the phone goes, the first one and a changed one.
        for (answer in listOf(PROTON_STATUS_ACCEPTED, PROTON_STATUS_DECLINED, PROTON_STATUS_TENTATIVE)) {
            assertTrue(answerGoes(answer, PROTON_STATUS_NEEDS_ACTION))
            assertTrue(answerGoes(answer, null))
        }
        assertTrue(answerGoes(PROTON_STATUS_DECLINED, PROTON_STATUS_ACCEPTED))
        // Asked before the request, and settled without one: the row's other changes go their own way (the personal part).
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        val asked = adapter.indexOf("} else if (!answerGoes(protonStatus, stored?.status, answerIsSynced(known, parts, row, allMyEmails))) {")
        assertTrue(asked in 0 until adapter.indexOf("val statusResp = apiClient.updateAttendeeStatus("))
    }

    @Test
    fun `an answer given in Proton web stays when only a reminder was changed on the phone`() {
        val accepted = android.provider.CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED
        val declined = android.provider.CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED
        val invited = android.provider.CalendarContract.Attendees.ATTENDEE_STATUS_INVITED
        val synced = PersonalBaseline.State("1:15", null)
        val reminder = PersonalBaseline.State("1:30", null)
        // "Yes" on the phone, taken by Proton; the row beside it is the one the calendar provider makes.
        val record = PersonalBaseline.withAnswer(PersonalBaseline.encode(synced, inherits = false), PersonalBaseline.answerText(listOf(accepted, invited)))
        fun goes(baseline: String?, statuses: List<Int>, phone: PersonalBaseline.State, answer: Int, stored: Int?) =
            answerGoes(answer, stored, PersonalBaseline.answerIsSynced(baseline, PersonalBaseline.answerText(statuses), phone))
        // Then "No" in Proton web, and a reminder changed on the phone.
        assertFalse(goes(record, listOf(invited, accepted), reminder, PROTON_STATUS_ACCEPTED, PROTON_STATUS_DECLINED))
        // An answer changed on the phone goes, with a reminder and without.
        assertTrue(goes(record, listOf(declined, invited), reminder, PROTON_STATUS_DECLINED, PROTON_STATUS_TENTATIVE))
        assertTrue(goes(record, listOf(declined, invited), synced, PROTON_STATUS_DECLINED, PROTON_STATUS_ACCEPTED))
        // "Yes" given again on the phone: nothing else explains why the invitation goes up.
        assertTrue(goes(record, listOf(accepted, invited), synced, PROTON_STATUS_ACCEPTED, PROTON_STATUS_DECLINED))
        // No record of the answer (given before 2.2.12, or never taken by Proton): as before.
        assertTrue(goes(PersonalBaseline.encode(synced, inherits = false), listOf(accepted), reminder, PROTON_STATUS_ACCEPTED, PROTON_STATUS_DECLINED))
        assertTrue(goes(null, listOf(accepted), reminder, PROTON_STATUS_ACCEPTED, PROTON_STATUS_DECLINED))
        // Nobody answered on Proton (or the answer is not known there): the phone's goes.
        // Proton has none any more: the organiser moved the meeting, or an answer to the whole series took it back (review).
        assertFalse(goes(record, listOf(accepted, invited), reminder, PROTON_STATUS_ACCEPTED, PROTON_STATUS_NEEDS_ACTION))
        // The recorded answer goes before a new one does: "No", its answer lost, and back to "Yes" is no old answer.
        val adapter = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        val answer = adapter.substringAfter("private suspend fun uploadAttendeeRsvp(")
        assertTrue(answer.indexOf("record = mapping.copy(personalBaseline = PersonalBaseline.underWay(mapping.personalBaseline))") in 0 until answer.indexOf("apiClient.updateAttendeeStatus("))
        assertTrue(adapter.contains("settleInviteePersonalPart(account, record, parts,"))
        assertTrue(goes(record, listOf(accepted, invited), reminder, PROTON_STATUS_ACCEPTED, null))
    }
}
