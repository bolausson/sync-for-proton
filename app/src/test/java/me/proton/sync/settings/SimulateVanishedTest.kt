package me.proton.sync.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * The debug section's "Simulate vanished events" button removes the rows a mapping names, nothing else (2.2.10). Until
 * then it deleted every row of the chosen calendar, so a test phone lost the events that exist only there: never
 * uploaded, or new events held in a shared calendar, waiting or kept, which no sync brings back. It now runs
 * BulkDeletionDebug.simulateVanished, the same removal as the event-vanish fixture, which its button mode runs too.
 * Made-up row ids only.
 */
class SimulateVanishedTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    /** [text]'s code without its comment lines, on one line with single spaces. */
    private fun code(text: String): String = text.lines()
        .filterNot { line -> line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }
        .joinToString(" ")
        .replace(Regex("\\s+"), " ")

    private fun body(text: String, signature: String): String {
        assertTrue("$signature not found", text.contains(signature))
        return text.substringAfter(signature).substringBefore("\n    }\n")
    }

    @Test
    fun `only the mapped rows are taken, each once and in order`() {
        // 11 and 12 exist only on the phone (never uploaded, or held in a shared calendar), 13 is gone already.
        assertEquals(listOf(3L, 7L, 9L), BulkDeletionDebug.mappedRows(listOf(9L, 11L, 3L, 12L, 7L, 3L), setOf(3L, 7L, 9L, 13L)))
        assertEquals(emptyList<Long>(), BulkDeletionDebug.mappedRows(listOf(11L, 12L), setOf(3L)))
        assertEquals(emptyList<Long>(), BulkDeletionDebug.mappedRows(emptyList(), setOf(3L)))
    }

    @Test
    fun `the button removes through the fixture's mapped-only path, then asks for the calendar sync`() {
        val activity = source("settings/SyncSettingsActivity.kt")
        val run = code(body(activity, "private fun runSimulateVanished("))
        assertTrue(run, run.contains("BulkDeletionDebug.simulateVanished(applicationContext, syncDatabase, account, calId)"))
        // No delete of its own any more: the whole calendar went by its id.
        assertFalse(run, run.contains("contentResolver.delete("))
        assertFalse(run, run.contains("CALENDAR_ID"))

        val debug = source("settings/BulkDeletionDebug.kt")
        val simulate = code(body(debug, "suspend fun simulateVanished("))
        assertTrue(simulate, simulate.contains(
            "val done = removeMappedRows(context, db, account, calendarRows(context, account, calendarId), tombstone = false)"
        ))
        assertTrue(simulate, simulate.contains("val bundle = SyncScheduling.userSyncExtras(context, account.name, userSyncNow = true)"))
        assertTrue(simulate, simulate.contains("ContentResolver.requestSync(account, SyncConstants.AUTHORITY_CALENDAR, bundle)"))
        assertTrue(simulate, simulate.indexOf("removeMappedRows(") < simulate.indexOf("ContentResolver.requestSync("))

        // The one delete of rows: the mapped ones only, for the fixture and the button alike.
        val remove = code(body(debug, "private suspend fun removeMappedRows("))
        assertTrue(remove, remove.contains("val gone = mappedRows(rows, mapped)"))
        assertTrue(remove, remove.contains("for (chunk in gone.chunked(400))"))
        assertEquals(debug, 1, Regex(Regex.escape("contentResolver.delete(")).findAll(code(debug)).count())
    }

    @Test
    fun `the event-vanish verb's button mode runs the button's code for one calendar`() {
        val debug = code(source("settings/BulkDeletionDebug.kt"))
        assertTrue(debug, debug.contains("val done = simulateVanished(context, db, account, calendar)"))
        // The debug script is not part of the public source, whose build check runs these tests from app/ alone.
        val file = File("../tools/debug/sync-debug.sh")
        Assume.assumeTrue("no debug script in this source tree", file.exists())
        val script = file.readText()
        assertTrue(script.contains("button) args+=(--ez button true) ;;"))
        assertTrue(script.contains("[ \"\$mode\" != button ] || usage"))
    }
}
