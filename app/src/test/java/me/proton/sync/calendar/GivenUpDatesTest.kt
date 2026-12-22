package me.proton.sync.calendar

import android.provider.CalendarContract
import me.proton.sync.SyncPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Events from before 1970 that a version up to 2.2.9 gave up with a log line only (B-126): named once, as 2.2.10 names the ones it
 * gives up itself.
 */
class GivenUpDatesTest {

    @Test
    fun `it looks for the phone's own events with a start Proton has no date for, and for nothing else`() {
        val (selection, args) = ProtonDates.givenUpSelection("me.example")
        assertEquals(
            "account_type = ? AND account_name = ? AND deleted = 0 AND dirty = 0 AND " +
                "(_sync_id IS NULL OR _sync_id = '' OR calendar_access_level >= 600) AND " +
                "original_id IS NULL AND (original_sync_id IS NULL OR original_sync_id = '') AND (dtstart < ? OR dtstart >= ?)",
            selection
        )
        assertEquals(listOf(me.proton.sync.ProtonSyncApp.ACCOUNT_TYPE, "me.example", "0", "2145916800000"), args.toList())
        // The same bounds the upload gives an event up by.
        assertTrue(ProtonDates.hasStart(args[2].toLong()) && !ProtonDates.hasStart(args[2].toLong() - 1))
        assertTrue(ProtonDates.hasStart(args[3].toLong() - 1) && !ProtonDates.hasStart(args[3].toLong()))
    }

    @Test
    fun `several are one line with the reason once, the first by name and the rest as a number`() {
        assertEquals("Ann, Ben", ProtonDates.namesOf(listOf("Ben", "Ann")))
        assertEquals("a", ProtonDates.namesOf(listOf("a", " ", "")))
        assertEquals("", ProtonDates.namesOf(listOf("")))
        assertEquals("b01, b02, b03, b04, b05, b06, b07, b08, b09, b10 (+15)", ProtonDates.namesOf((25 downTo 1).map { "b%02d".format(it) }))
    }

    @Test
    fun `it runs once per account, before the notice is posted, and names each event with the reason`() {
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")
        fun body(signature: String): String {
            assertTrue(signature, adapter.contains(signature))
            return adapter.substringAfter(signature).substringBefore("\n    }\n").lines().filterNot { it.trim().startsWith("//") }
                .joinToString(" ").replace(Regex("\\s+"), " ")
        }
        val upload = body("private suspend fun uploadDirtyEvents(")
        val post = upload.indexOf("postRejectedEvents(account.name)")
        assertTrue(upload, upload.indexOf("named = nameEventsGivenUpBefore(account, provider)") in 0 until post)
        // Done once the notice is out, and Android shows it: ended before, or with notifications off, the next sync names them.
        assertTrue(upload, upload.indexOf("if (named && SyncNotificationHelper.showsPrompts(context)) prefs.edit().putBoolean(SyncPreferences.datesGivenUpNamedKey(account.name), true).apply()") > post)
        val look = body("private fun nameEventsGivenUpBefore(")
        assertTrue(look, look.contains("if (prefs.getBoolean(key, false)) return false"))
        assertTrue(look, look.contains("R.string.notification_events_rejected_date"))
        // Not read is not done: the next sync looks again.
        assertTrue(look, look.contains("?: return false"))
        assertTrue(look, look.contains("rejectedEventTitle(ProtonDates.namesOf(titles)) to"))
        assertEquals("dates_given_up_named_me", SyncPreferences.datesGivenUpNamedKey("me"))
        assertTrue("dates_given_up_named_" in SyncPreferences.ACCOUNT_SCOPED_PREFIXES)
        assertEquals("_sync_id", CalendarContract.Events._SYNC_ID)
    }
}
