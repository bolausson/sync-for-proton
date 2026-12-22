package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * The event_instances debug verb (2.2.10, EventExpansion): one event row's occurrences as the calendar provider holds them,
 * read-only, ids and times only, so a phone check tells whether a write made the provider expand the row again
 * (REG-T03d). Made-up values only.
 */
class EventInstancesDebugTest {

    @Test
    fun `the window is 45 days unless a sensible number is given`() {
        assertEquals(45, EventInstancesDebug.DEFAULT_DAYS)
        assertEquals(45, EventInstancesDebug.days(0))
        assertEquals(45, EventInstancesDebug.days(-3))
        assertEquals(45, EventInstancesDebug.days(100_000))
        assertEquals(1, EventInstancesDebug.days(1))
        assertEquals(21, EventInstancesDebug.days(21))
        assertEquals(3660, EventInstancesDebug.days(3660))
    }

    @Test
    fun `each instance is its begin, its end and its length, and the lengths are counted`() {
        val begin = 1_797_325_200_000L // 2026-12-15T09:00:00Z
        assertEquals(
            "instance 2/6: 2026-12-15T09:00:00Z to 2026-12-15T10:30:00Z, 5400 s",
            EventInstancesDebug.line(1, 6, begin, begin + 5_400_000)
        )
        // An occurrence ending before it starts shows so: the bug REG-T03d found, an hour before its start.
        assertTrue(EventInstancesDebug.line(0, 1, begin, begin - 3_600_000).endsWith(", -3600 s"))
        val week = 7 * 86_400_000L
        assertEquals(
            "172800 s x2, 86400 s x1",
            EventInstancesDebug.lengths(listOf(begin to begin + 172_800_000, begin + week to begin + week + 172_800_000, 0L to 86_400_000L))
        )
        assertEquals("none", EventInstancesDebug.lengths(emptyList()))
    }

    @Test
    fun `the header shows the row's times and flags, never a title or the rule's text`() {
        val header = EventInstancesDebug.header(
            eventId = 42L, dtStart = 1_797_292_800_000L, dtEnd = null, duration = "P2D", allDay = true, repeats = true,
            singleEdit = false, status = 1, dirty = false, deleted = false, lastDate = null,
        )
        assertEquals(
            "row 42: dtstart 1797292800000 (2026-12-15T00:00:00Z), dtend none, duration P2D, allDay 1, repeats, status 1, dirty 0, " +
                "deleted 0, lastDate none",
            header
        )
        assertTrue(EventInstancesDebug.header(7L, null, null, "", false, false, true, null, true, false, null).contains(
            "dtstart none, dtend none, duration none, allDay 0, single edit, status none, dirty 1"
        ))
        assertTrue(EventInstancesDebug.header(7L, 1L, 2L, null, false, false, false, null, false, true, 2L).contains("one-off"))
    }

    @Test
    fun `the verb is read-only, reached through the debug command, and in the script`() {
        val debug = File("src/main/java/me/proton/sync/calendar/EventInstancesDebug.kt").readText()
        for (never in listOf(".update(", ".insert(", ".delete(", "apiClient", "applyBatch", "TITLE", "RRULE)")) {
            assertFalse(never, debug.contains(never))
        }
        // The row must be this account's.
        assertTrue(debug.contains("c.getString(0) != account.name || c.getString(1) != account.type) return@use null"))
        assertTrue(debug.contains("\"\${CalendarContract.Instances.EVENT_ID} = ?\""))
        val activity = File("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt").readText()
        assertTrue(activity.contains("\"window_fixture\", \"download_fault\", \"stale_fixture\", \"event_instances\" -> debugCalendarDownloadFixture(command, account, intent, tag)"))
        assertTrue(activity.contains("command == \"event_instances\" && eventId != null ->\n                        EventInstancesDebug.show(applicationContext, account, eventId, days)"))
        // The debug script is not part of the public source, whose build check runs these tests from app/ alone.
        val file = File("../tools/debug/sync-debug.sh")
        Assume.assumeTrue("no debug script in this source tree", file.exists())
        val script = file.readText()
        assertTrue(script.contains("event-instances <account> <android_event_id> [days]"))
        assertTrue(script.contains(
            "--es debug_command event_instances --es account \"\$(dq \"\$2\")\" --es section calendar \\\n      --el event_id \"\$3\" --ei days \"\$days\""
        ))
    }
}
