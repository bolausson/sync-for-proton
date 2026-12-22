package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * An event that starts on a date Proton's calendar does not have (ProtonDates: before 1970 or after 2037) is given up and named
 * in the rejected-events notice (2.2.10, round 12). Through round 11 only a log line said so: a yearly birthday entered on the
 * phone with its birth year 1958 never reached Proton and nobody was told. Made-up accounts and titles only.
 */
class ProtonDatesTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val REASON = "notification_events_rejected_date"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    private fun day(text: String): Long = LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun `an event that starts before 1970 or after 2037 has no date on Proton`() {
        // The birthday with its birth year, all day (Android keeps it at its UTC midnight) and with a time.
        assertFalse(ProtonDates.hasStart(day("1958-03-14")))
        assertFalse(ProtonDates.hasStart(LocalDateTime.parse("1969-12-31T12:00").atZone(ZoneId.of("Europe/Berlin")).toInstant().toEpochMilli()))
        assertFalse(ProtonDates.hasStart(day("2038-01-02")))
        assertFalse(ProtonDates.hasStart(day("4500-08-31")))
        // Proton's first and last date go up, the last one at any time of the day.
        assertTrue(ProtonDates.hasStart(day("1970-01-01")))
        assertTrue(ProtonDates.hasStart(day("2026-12-21")))
        assertTrue(ProtonDates.hasStart(day("2037-12-31")))
        assertTrue(ProtonDates.hasStart(LocalDateTime.parse("2037-12-31T23:30").toInstant(ZoneOffset.UTC).toEpochMilli()))
    }

    @Test
    fun `the upload gives such an event up before it is a create or an update, and names it`() {
        val upload = body("private suspend fun uploadModifiedEvent(")
        val given = upload.indexOf("if (!ProtonDates.hasStart(row.dtStartMillis)) { giveUpForItsDate(provider, account, androidEventId, row, syncResult) return UploadOutcome.DONE }")
        assertTrue(upload, given >= 0)
        assertTrue("for new events and for edits alike", given < upload.indexOf("val existingMapping = calendarEventSyncDao.getByAndroidId(account.name, androidEventId)"))
        assertTrue(given < upload.indexOf("return uploadUpdateEvent(") && given < upload.indexOf("return uploadCreateEvent("))

        val gives = body("private fun giveUpForItsDate(")
        // Its DIRTY flag goes, so no later sync tries or names it again; a version saved since this one was read stays pending.
        val waited = gives.indexOf("val waited = isRowDirty(provider, androidEventId)")
        val settled = gives.indexOf("val settled = clearSentEdit(provider, account, androidEventId, row.asRead)")
        assertTrue("whether a change of its own waited is read before the flag goes", waited in 0 until settled)
        assertTrue(
            gives,
            gives.contains(
                "if (waited && settled) RejectedEventNotices.addUpload( account.name, " +
                    "rejectedEventTitle(row.title) to context.getString(me.proton.sync.R.string.$REASON) )"
            )
        )
        // As every other give-up: its earlier failures and a "Keep mine" that chose it go, and no title is logged.
        assertTrue(gives, gives.contains("clearUploadRejectionCounter(account.name, androidEventId) retireKeepMine(account, androidEventId)"))
        assertFalse(gives, gives.substringBefore("val waited").contains("title"))
    }

    @Test
    fun `the notice names each event given up, two of one title as well, with a reason the app has in every language`() {
        val account = "made-up-r12-dates"
        RejectedEventNotices.take(account)
        // Two birthdays entered before one sync: named once, only one of them would be corrected (review finding R12-REV-6).
        repeat(2) { RejectedEventNotices.addUpload(account, "Made-up birthday" to "a reason") }
        assertEquals(List(2) { "Made-up birthday" to "a reason" }, RejectedEventNotices.take(account))
        // The next sync's upload has nothing to say of it.
        assertEquals(emptyList<Pair<String, String>>(), RejectedEventNotices.take(account))
        val languages = File("src/main/res").listFiles { f -> f.isDirectory && File(f, "strings.xml").exists() }!!
        assertEquals(25, languages.size)
        for (dir in languages) assertTrue(dir.name, File(dir, "strings.xml").readText().contains("name=\"$REASON\""))
    }
}
