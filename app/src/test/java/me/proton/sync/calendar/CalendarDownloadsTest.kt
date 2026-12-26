package me.proton.sync.calendar

import com.google.gson.Gson
import me.proton.sync.api.models.CalendarEventDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** What an unfinished download of a calendar keeps for the next sync (2.3.4, B-146). */
class CalendarDownloadsTest {

    @get:Rule val folder = TemporaryFolder()
    private var now = 1_000_000_000_000L
    private val root get() = File(folder.root, "calendar-downloads")
    private val downloads by lazy { CalendarDownloads(root) { now } }

    private fun event(id: String, more: String = "") = Gson().fromJson(
        """{"ID":"$id","CalendarID":"c","CreateTime":1,"LastEditTime":5,"StartTime":1,"EndTime":2,"FullDay":0,"UID":"u-$id","IsOrganizer":1,
           "SharedEvents":[{"Type":2,"Data":"BEGIN:VCALENDAR","Signature":"s","Author":"a"}],"CalendarEvents":[]$more}""",
        CalendarEventDetail::class.java
    )

    @Test
    fun `it goes on where the last one ended`() {
        assertNull(downloads.kept("me", "cal"))
        downloads.begin("me", "cal", "cursor==")!!.apply { add(listOf(event("1"), event("2"))); add(listOf(event("3"))) }
        val kept = downloads.kept("me", "cal")!!
        assertEquals("cursor==", kept.cursor)
        assertEquals(listOf("1", "2", "3"), kept.events().keys.toList())
        kept.add(listOf(event("2", ""","Color":"#EC3E7C""""), event("4")))
        val then = downloads.kept("me", "cal")!!.events()
        assertEquals(setOf("1", "2", "3", "4"), then.keys)
        assertEquals("the newest", "#EC3E7C", then.getValue("2").color)
        assertNull("another calendar's", downloads.kept("me", "other"))
        assertNull("another account's", downloads.kept("you", "cal"))
    }

    @Test
    fun `an event comes back as Proton sent it`() {
        // No reminders of its own (null) and none at all (empty) are two things (ClearedReminders).
        for (more in listOf("", ""","Notifications":null""", ""","Notifications":[]""", ""","Notifications":[{"Type":1,"Trigger":"-PT15M"}]""", ""","IsPersonalSingleEdit":true""")) {
            val sent = event("1", more)
            downloads.begin("me", "cal", "c")!!.add(listOf(sent))
            assertEquals(more, sent, downloads.kept("me", "cal")!!.events().getValue("1"))
        }
    }

    @Test
    fun `a part cut off while it was written is left out`() {
        downloads.begin("me", "cal", "c")!!.apply { add(listOf(event("1"))); add(listOf(event("2"))) }
        val parts = root.walk().filter { it.name.endsWith(".gz") }.sortedBy { it.name }.toList()
        parts[1].writeBytes(parts[1].readBytes().copyOf(20))
        assertEquals(setOf("1"), downloads.kept("me", "cal")!!.events().keys)
    }

    @Test
    fun `it goes once it is used, too old, or its account is gone`() {
        downloads.begin("me", "cal", "c"); downloads.drop("me", "cal"); assertNull(downloads.kept("me", "cal"))
        downloads.begin("me", "cal", "c"); now += CalendarDownloads.KEEP_MILLIS + 1; assertNull(downloads.kept("me", "cal"))
        downloads.begin("me", "cal", "c"); now -= 1; assertNull("a clock set back", downloads.kept("me", "cal"))
        downloads.begin("me", "old", "c"); now += CalendarDownloads.KEEP_MILLIS + 1; downloads.begin("me", "new", "c"); downloads.dropOld()
        assertEquals(1, root.walk().count { it.name == "start" })
        downloads.begin("you", "cal", "c"); downloads.dropOthers(listOf("you")); assertNull(downloads.kept("me", "new")); assertTrue(downloads.kept("you", "cal") != null)
        downloads.dropAccount("you"); assertEquals(0, root.walk().count { it.isFile })
    }

    @Test
    fun `the days count from the last part`() {
        downloads.begin("me", "cal", "c")!!.add(listOf(event("1")))
        for (day in 1..5) { now += 24 * 3600 * 1000L; downloads.kept("me", "cal")!!.add(listOf(event("d$day"))); downloads.dropOld() }
        assertEquals(6, downloads.kept("me", "cal")!!.events().size)
        assertEquals("c", downloads.kept("me", "cal")!!.cursor)
        now += CalendarDownloads.KEEP_MILLIS + 1; downloads.dropOld(); assertEquals(0, root.walk().count { it.isFile })
    }

    @Test
    fun `its folder names neither the account nor the calendar, and no backup takes it`() {
        downloads.begin("someone@example.com", "calendarId", "c")
        assertFalse(root.walk().any { "someone" in it.name || "calendarId" in it.name })
        assertTrue(File("src/main/java/me/proton/sync/calendar/CalendarDownloads.kt").readText().contains("File(context.noBackupFilesDir, \"calendar-downloads\")"))
    }

    @Test
    fun `a folder that cannot be written fails no sync`() {
        val file = folder.newFile("not a folder")
        val none = CalendarDownloads(file) { now }
        assertNull(none.begin("me", "cal", "c")); assertNull(none.kept("me", "cal")); none.drop("me", "cal"); none.dropOld(); none.dropAccount("me"); none.dropOthers(emptyList())
    }
}
