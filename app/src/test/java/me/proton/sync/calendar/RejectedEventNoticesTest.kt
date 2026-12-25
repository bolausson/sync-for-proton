package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The lines of the rejected-events notice are kept until a notice took them (RejectedEventNotices, B-021, 2.2.10). Until
 * 2.2.10 every upload opened its list empty and posted it only at its end, so the give-up lines of an upload that stopped
 * early (a sync cancelled for a dropped connection, a request that threw out of it) were dropped by the next upload, and
 * those events were never named. Made-up accounts and titles only.
 */
class RejectedEventNoticesTest {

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

    private fun count(text: String, what: String): Int = Regex(Regex.escape(what)).findAll(text).count()

    @Test
    fun `a line given up by an upload that stopped early waits for the next notice, which names it`() {
        val account = "made-up-b021-a"
        RejectedEventNotices.take(account)
        // The first upload gives an event up and is cancelled before its end: no notice took the line.
        RejectedEventNotices.addUpload(account, "Made-up dentist" to "Proton error code 2000")
        // The next upload opens nothing empty: its own give-up joins the one that waits, and its notice names both.
        RejectedEventNotices.addUpload(account, "Made-up lunch" to "Proton error code 2001")
        assertEquals(
            listOf("Made-up dentist" to "Proton error code 2000", "Made-up lunch" to "Proton error code 2001"),
            RejectedEventNotices.take(account)
        )
        // Taken means shown: the notice after it has nothing to repeat.
        assertEquals(emptyList<Pair<String, String>>(), RejectedEventNotices.take(account))
    }

    @Test
    fun `the pass's deletions come first, a line each, and one series put back is named once`() {
        val account = "made-up-b021-b"
        RejectedEventNotices.take(account)
        RejectedEventNotices.addUpload(account, "Made-up series" to "refused", once = true)
        RejectedEventNotices.addUpload(account, "Made-up series" to "refused", once = true)
        RejectedEventNotices.addPass(account, "(no title)" to "comes back")
        RejectedEventNotices.addPass(account, "(no title)" to "comes back")
        RejectedEventNotices.addUpload(account, "Made-up twice" to "Proton error code 2000")
        RejectedEventNotices.addUpload(account, "Made-up twice" to "Proton error code 2000")
        assertEquals(
            listOf(
                "(no title)" to "comes back", "(no title)" to "comes back",
                "Made-up series" to "refused",
                "Made-up twice" to "Proton error code 2000", "Made-up twice" to "Proton error code 2000",
            ),
            RejectedEventNotices.take(account)
        )
    }

    @Test
    fun `each account keeps its own lines`() {
        RejectedEventNotices.take("made-up-b021-c")
        RejectedEventNotices.take("made-up-b021-d")
        RejectedEventNotices.addUpload("made-up-b021-c", "Made-up one" to "x")
        assertEquals(emptyList<Pair<String, String>>(), RejectedEventNotices.take("made-up-b021-d"))
        assertEquals(listOf("Made-up one" to "x"), RejectedEventNotices.waiting("made-up-b021-c"))
        assertEquals(listOf("Made-up one" to "x"), RejectedEventNotices.take("made-up-b021-c"))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `every upload posts what waits however it ends, and nothing empties the lines but that notice`() {
        // Inside the try since 2.2.10 the conversion of a calendar app's series saved with DTEND and no DURATION
        // (SeriesLengths), which never throws, comes first: the notice is posted however that ends too.
        val upload = squash(code(body("private suspend fun uploadDirtyEvents(")))
        assertEquals(
            upload,
            "account: Account, provider: ContentProviderClient, syncResult: SyncResult, " +
                "calendars: List<CalendarInfo> ) { val prefs = PreferenceManager.getDefaultSharedPreferences(context) var named = false " +
                "try { convertSeriesLengths(account, provider, null, \"before the upload\") " +
                "runCancelledEditRepair(account, provider) settleUnsureEmails(account, provider) named = nameEventsGivenUpBefore(account, provider) uploadDirtyRows(account, provider, syncResult, calendars) } " +
                "finally { postRejectedEvents(account.name) if (named && SyncNotificationHelper.showsPrompts(context)) " +
                "prefs.edit().putBoolean(SyncPreferences.datesGivenUpNamedKey(account.name), true).apply() }",
            upload.trim()
        )
        // The upload itself never opens or empties the lines: only the notice takes them.
        val rows = squash(code(body("private suspend fun uploadDirtyRows(")))
        assertFalse(rows, rows.contains("RejectedEventNotices") || rows.contains("postRejectedEvents("))
        val post = squash(code(body("private fun postRejectedEvents(")))
        assertTrue(post, post.contains("val gaveUp = RejectedEventNotices.take(accountName) if (gaveUp.isEmpty()) return"))
        assertTrue(post, post.contains("SyncNotificationHelper.notifyEventsRejected(context, accountName, gaveUp)"))
        // Never in place of what ended the upload.
        assertTrue(post, post.contains("} catch (e: Exception) {"))
        val all = squash(code(adapter))
        assertEquals(all, 1, count(all, "RejectedEventNotices.take("))
        assertEquals(all, 1, count(all, "postRejectedEvents(account.name)"))
        assertEquals(all, 1, count(all, "SyncNotificationHelper.notifyEventsRejected("))
        // Kept for the process, outside the adapter that Android creates again with its service, and never on storage.
        for (gone in listOf("gaveUpByAccount", "passGaveUpByAccount", "takeGaveUpList")) assertFalse(gone, all.contains(gone))
        val store = File("src/main/java/me/proton/sync/calendar/RejectedEventNotices.kt").readText()
        assertTrue(store.contains("internal object RejectedEventNotices {"))
        for (storage in listOf("SharedPreferences", "PreferenceManager", "File(", "Room")) assertFalse(storage, store.contains(storage))
    }

    @Test
    fun `what a line records waits until the notice was shown`() {
        val account = "made-up-b048"
        var told = 0
        RejectedEventNotices.addUpload(account, "Made-up" to "x", once = true) { told++ }
        RejectedEventNotices.take(account)
        RejectedEventNotices.shown(account, false)
        assertEquals("nobody saw it", 0, told)
        RejectedEventNotices.addUpload(account, "Made-up" to "x", once = true) { told++ }
        RejectedEventNotices.take(account)
        // One that comes in between waits for its own notice.
        RejectedEventNotices.addUpload(account, "Another" to "x") { told += 10 }
        RejectedEventNotices.shown(account, true)
        assertEquals(1, told)
        RejectedEventNotices.take(account)
        RejectedEventNotices.shown(account, true)
        assertEquals(11, told)
    }

    @Test
    fun `every give-up adds its line to the store`() {
        val all = squash(code(adapter))
        // Since 2.2.10 also a cancelled single edit whose deletion Proton refused (restoreCancelledEdit, GuestExclusions), and an
        // event that starts on a date Proton does not have (giveUpForItsDate, ProtonDatesTest). Since 2.2.11 also the events an
        // older version gave up for their date (nameEventsGivenUpBefore) and guest emails that failed three times, also ones it took a later sync
        // to tell (settleUnsureEmail). Since 2.2.13 one date of an invited series changed on the phone (keepGuestsDate), and
        // an answer whose email to the organiser failed for good (sendReplies). Since 2.3.2 the guests nothing can go to
        // (nameUnreachable) and those whose cancellation goes no more (tellNotCancelled).
        assertEquals(all, 13, count(all, "RejectedEventNotices.addUpload("))
        assertEquals(all, 1, count(all, "RejectedEventNotices.addUpload(account.name, rejectedEventTitle(title) to reason, once = true)"))
        assertEquals(all, 1, count(all, "RejectedEventNotices.addUpload(account.name, rejectedEventTitle(localEventTitle(provider, rowId)) to reason, once = true)"))
        assertEquals(all, 1, count(all, "RejectedEventNotices.addPass("))
    }
}
