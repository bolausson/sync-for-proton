package me.proton.sync

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The owner's rule for the log lines 2.2.0 added (2026-11-21), every line's since 2.2.10 (review finding F4 of B-117):
 * calendar names and the apps that wrote events appear only while Verbose logging is on; otherwise a calendar is its id
 * and an app is "another app". Made-up names only.
 */
class LogNamesTest {

    @After
    fun verboseOff() = SyncLog.setVerboseEnabled(false)

    @Test
    fun `without Verbose logging no name reaches a line`() {
        SyncLog.setVerboseEnabled(false)
        assertFalse(LogNames.shown())
        assertEquals("calendar 7", LogNames.calendar("Home", 7L))
        assertEquals("calendar abcd1234", LogNames.calendar("Home", "abcd1234"))
        assertEquals("", LogNames.named("Home"))
        assertEquals("another app", LogNames.app("com.example.booking"))
        assertEquals("an app", LogNames.app("com.example.booking", instead = "an app"))
        // No writer recorded stays no writer recorded.
        assertNull(LogNames.app(null))
    }

    @Test
    fun `with Verbose logging the names are shown as before`() {
        SyncLog.setVerboseEnabled(true)
        assertTrue(LogNames.shown())
        assertEquals("'Home'", LogNames.calendar("Home", 7L))
        assertEquals(" ('Work')", LogNames.named("Work"))
        assertEquals("com.example.booking", LogNames.app("com.example.booking"))
        assertNull(LogNames.app(null))
        // Nothing to show: the id, or nothing after it.
        assertEquals("calendar 7", LogNames.calendar(null, 7L))
        assertEquals("calendar 7", LogNames.calendar(" ", 7L))
        assertEquals("", LogNames.named(null))
        assertEquals("a calendar", LogNames.calendar(null, null))
    }

    @Test
    fun `the calendar sync's form keeps the id and adds the name only with Verbose logging`() {
        SyncLog.setVerboseEnabled(false)
        assertEquals("calendar abcd1234", LogNames.calendarWithId("abcd1234", "Home"))
        assertEquals("calendar 7", LogNames.calendarWithId(7L, "Home"))
        SyncLog.setVerboseEnabled(true)
        assertEquals("calendar abcd1234 ('Home')", LogNames.calendarWithId("abcd1234", "Home"))
        assertEquals("calendar abcd1234", LogNames.calendarWithId("abcd1234", null))
        assertEquals("calendar abcd1234", LogNames.calendarWithId("abcd1234", ""))
    }

    @Test
    fun `a backup file named after its calendar is named only with Verbose logging`() {
        val e = java.io.IOException("open failed: content://example.test/document/primary%3ABackups%2FHome.ics")
        SyncLog.setVerboseEnabled(false)
        val hidden = me.proton.sync.backup.SafBackupStorage.writeFailedLine("Failed writing", "Home.ics", e)
        assertEquals("Failed writing a calendar's file: IOException", hidden)
        // The other files say nothing about the user, and keep the whole message.
        assertEquals(
            "Failed writing contacts.vcf: IOException ${e.message}",
            me.proton.sync.backup.SafBackupStorage.writeFailedLine("Failed writing", "contacts.vcf", e),
        )
        SyncLog.setVerboseEnabled(true)
        assertEquals(
            "Failed writing a calendar's file ('Home.ics'): IOException ${e.message}",
            me.proton.sync.backup.SafBackupStorage.writeFailedLine("Failed writing", "Home.ics", e),
        )
    }

    /**
     * An expression of a log line that is a calendar's name: the calendar sync's names for it, and a calendar's own
     * (CalendarInfo.name). An account's name is no calendar's and may stay (round 2 of B-023 kept it everywhere).
     */
    private val calendarName = Regex("""\b(?:calDisplayName|displayName|calendarName|calName)\b|\b(?:cal|calInfo)\.name\b""")

    /** Files whose displayName is an account's: the sign-in's chooser and a backup's import. */
    private val accountDisplayNames = setOf("LoginActivity.kt", "ImportManager.kt")

    @Test
    fun `no line logged without Verbose logging names a calendar by its name`() {
        // Review finding F4 of B-117: about eighty lines of the calendar sync, the range trim's and the backup's quoted a
        // calendar's name at INFO, WARN or ERROR, while the Verbose logging text says the log names calendars only while
        // it is on. A recorded reason reaches the log too, in the run's FAILED line. SyncLog.d lines show only with
        // Verbose logging, and the debug commands' own files only in debug builds.
        val calls = Regex("""SyncLog\.[iwe]\(|SyncUtils\.recordSwallowed(?:Failure|Note)\(""")
        val interpolation = Regex("""\$\{((?:[^{}]|\{[^}]*\})*)\}|\$(\w+)""")
        val files = DataClassSources.files.filterNot { it.invariantSeparatorsPath.startsWith("src/debug/") }
            .filterNot { "Debug" in it.name || it.name.endsWith("Fixture.kt") }
        assertTrue("${files.size} files", files.size > 100)
        val offenders = ArrayList<String>()
        for (file in files) {
            val text = file.readText().replace("\r\n", "\n")
            for (m in calls.findAll(text)) {
                val open = m.range.last
                val close = DataClassSources.closing(text, open)
                if (close < 0) continue
                var call = text.substring(open, close + 1)
                // What goes through LogNames is named only with Verbose logging.
                while (true) {
                    val at = Regex("""LogNames\.\w+\(""").find(call) ?: break
                    val end = DataClassSources.closing(call, at.range.last)
                    call = call.removeRange(at.range.first, if (end < 0) call.length else end + 1)
                }
                for (i in interpolation.findAll(call)) {
                    val expression = i.groupValues[1].ifEmpty { i.groupValues[2] }
                    if (!calendarName.containsMatchIn(expression)) continue
                    if (file.name in accountDisplayNames && Regex("""\b(?:acct\.)?displayName\b""").matches(expression)) continue
                    offenders += "${file.name}:${text.substring(0, open).count { it == '\n' } + 1} \${$expression}"
                }
            }
        }
        assertEquals("Name a calendar by its id, its name through LogNames", "", offenders.joinToString("\n"))
    }

    @Test
    fun `the Verbose logging info text says so, and keeps its other statements`() {
        // The switch says what the privacy policy says (owner, 2026-11-22).
        val strings = java.io.File("src/main/res/values/strings.xml").readText()
        val text = Regex("<string name=\"info_verbose_logging_body\">(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
            .find(strings)?.groupValues?.get(1)
        assertTrue(text != null)
        for (kept in listOf(
            "While it is on, the log also names your calendars and the apps that add events to them.",
            "The app replaces email addresses in the log with short codes",
            "it may include account and calendar names, so only share logs with the developer.",
            "Captures extra diagnostic detail", "Leave off for normal use.",
        )) {
            assertTrue("$kept: $text", text!!.contains(kept))
        }
    }
}
