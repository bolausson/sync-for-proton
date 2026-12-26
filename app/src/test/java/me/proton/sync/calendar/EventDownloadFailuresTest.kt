package me.proton.sync.calendar

import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.backup.BackupSettings
import me.proton.sync.contacts.ContactDeletionFailures
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * B-017 (2.2.10): a calendar event the download could not bring to the phone (its write failed, or its GET) gives its
 * run a reason and keeps the calendar's cursor unsaved, instead of counting as a skipped entry Android never reports;
 * one that never comes down fails its first three runs and is then only logged. An event that does not decrypt keeps
 * 2.2.9's own rule. Made-up accounts and ids only.
 */
class EventDownloadFailuresTest {

    private val account = "event-download-a@example.test"

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val CAL = "Y2FsZW5kYXItYQ=="
        const val OTHER_CAL = "Y2FsZW5kYXItYg=="
        const val EVENT_A = "ZXZlbnQtYQ=="
        const val EVENT_B = "ZXZlbnQtYg=="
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

    private fun shown(reason: String, cause: Throwable? = null): Int {
        val name = "event-download-shown-${reason.hashCode()}@example.test"
        SyncUtils.recordSwallowedFailure("calendar", name, reason, cause)
        return SyncNotificationHelper.friendlyMessageRes(SyncUtils.consumeSwallowedFailure("calendar", name)!!, true)
    }

    // ---- The text shown ---------------------------------------------------------------------------------------------

    @Test
    fun `the reasons name the calendar by the start of its id, never the event, and pick the right text`() {
        assertEquals("An event of calendar 'Y2FsZW5k' could not be written to this phone", EventDownloadFailures.writeReason(CAL))
        assertEquals("An event of calendar 'Y2FsZW5k' could not be downloaded: HTTP 503", EventDownloadFailures.getReason(CAL, 503))
        assertEquals("An event of calendar 'Y2FsZW5k' could not be downloaded", EventDownloadFailures.getReason(CAL, null))
        assertEquals(R.string.error_unexpected, shown(EventDownloadFailures.writeReason(CAL)))
        assertEquals(R.string.error_server_error, shown(EventDownloadFailures.getReason(CAL, 503)))
        assertEquals(R.string.error_too_many_requests, shown(EventDownloadFailures.getReason(CAL, 429)))
        assertEquals(R.string.error_request_rejected, shown(EventDownloadFailures.getReason(CAL, 422)))
        assertEquals(R.string.error_no_internet, shown(EventDownloadFailures.getReason(CAL, null), UnknownHostException("made-up.example.test")))
        assertEquals(R.string.error_timeout, shown(EventDownloadFailures.getReason(CAL, null), SocketTimeoutException("timeout")))
    }

    // ---- What a failed GET means ------------------------------------------------------------------------------------

    private fun c(http: Int?, code: Int? = null, cause: Throwable? = null, thrown: Int = if (http == null) 1 else 0) =
        EventDownloadFailures.classify(EventDownloadFailures.FailedGet(EVENT_A, http, code, cause), thrown)

    @Test
    fun `a GET Proton answers not found is gone, the connection's and the session's are passing, the rest refused`() {
        assertEquals(EventDownloadFailures.GetFailure.GONE, c(404))
        assertEquals(EventDownloadFailures.GetFailure.GONE, c(422, 2501))
        for (http in listOf(401, 408, 429, 500, 502, 503)) assertEquals("$http", EventDownloadFailures.GetFailure.TRANSIENT, c(http))
        // Proton's "human verification required" is about the session, never about the event.
        assertEquals(EventDownloadFailures.GetFailure.TRANSIENT, c(422, 9001))
        assertEquals(EventDownloadFailures.GetFailure.TRANSIENT, c(null, cause = UnknownHostException("made-up.example.test")))
        for (http in listOf(400, 403, 409, 200)) assertEquals("$http", EventDownloadFailures.GetFailure.REFUSED, c(http))
        assertEquals(EventDownloadFailures.GetFailure.REFUSED, c(422, 2001))
        // However many GETs threw beside them: Proton's answers are about their own events.
        assertEquals(EventDownloadFailures.GetFailure.REFUSED, c(403, thrown = 5))
        assertEquals(EventDownloadFailures.GetFailure.GONE, c(404, thrown = 5))
    }

    @Test
    fun `a GET that threw is passing, as a deletion that threw is, unless it is the only one of its fetch without a network cause`() {
        val parse = IllegalStateException("made-up parse failure")
        // Every GET of the fetch threw the same way (a field of Proton's answer the app cannot read, say): a fault of the
        // app or the session. It fails every run and counts nothing, so the events are never given up and the cursor is
        // never saved over them.
        for (thrown in listOf(2, 3, 40, 1000)) assertEquals("$thrown", EventDownloadFailures.GetFailure.TRANSIENT, c(null, cause = parse, thrown = thrown))
        // The only one: one event whose answer never reads. Counted like a refusal, or it would fail every sync.
        assertEquals(EventDownloadFailures.GetFailure.REFUSED, c(null, cause = parse, thrown = 1))
        // A network cause is passing however many threw, also as the cause of the exception thrown.
        assertEquals(EventDownloadFailures.GetFailure.TRANSIENT, c(null, cause = SocketTimeoutException("timeout"), thrown = 1))
        assertEquals(EventDownloadFailures.GetFailure.TRANSIENT, c(null, cause = java.io.IOException("made-up", UnknownHostException("x")), thrown = 1))
        // The fetch as noteFailedEventGets sees it: thirty events of an All-mode calendar whose answers all fail to read.
        // Run after run none is counted, so none is given up and the run keeps failing with its cause.
        val prefs = FakePrefs()
        val failures = (1..30).map { EventDownloadFailures.FailedGet("ZXZlbnQt$it", null, null, parse) }
        repeat(5) {
            val strikes = EventDownloadStrikes(prefs, account, CAL)
            val thrown = failures.count { it.httpCode == null }
            for (f in failures) {
                if (EventDownloadFailures.classify(f, thrown) == EventDownloadFailures.GetFailure.REFUSED) strikes.failed(f.eventId)
            }
            strikes.save(null)
        }
        assertEquals(emptyMap<String, Int>(), EventDownloadFailures.strikesOf(prefs, account, CAL))
        assertEquals(emptySet<String>(), EventDownloadFailures.givenUp(prefs, account))
    }

    @Test
    fun `a counted failure fails its first three runs only`() {
        assertEquals(3, EventDownloadFailures.MAX_REPORTED)
        for (n in 1..3) assertTrue("$n", EventDownloadFailures.failsRun(n))
        for (n in listOf(0, 4, 5, 1000)) assertFalse("$n", EventDownloadFailures.failsRun(n))
    }

    // ---- The counts ---------------------------------------------------------------------------------------------------

    @Test
    fun `an event that never comes down fails three runs, then is only counted, and one that comes down starts again`() {
        val prefs = FakePrefs()
        fun run(fails: Boolean, known: Set<String>? = null): Boolean {
            val strikes = EventDownloadStrikes(prefs, account, CAL)
            val failed = if (fails) EventDownloadFailures.failsRun(strikes.failed(EVENT_A)) else { strikes.succeeded(EVENT_A); false }
            strikes.save(known)
            return failed
        }
        assertEquals(listOf(true, true, true) + List(7) { false }, List(10) { run(fails = true) })
        assertEquals(mapOf(EVENT_A to 10), EventDownloadFailures.strikesOf(prefs, account, CAL))
        // It came down: forgotten, so a later failure is reported again.
        assertFalse(run(fails = false))
        assertEquals(emptyMap<String, Int>(), EventDownloadFailures.strikesOf(prefs, account, CAL))
        assertNull("the key goes with the last count", prefs.getString(SyncPreferences.eventDownloadStrikesKey(account), null))
        assertTrue(run(fails = true))
    }

    @Test
    fun `each calendar keeps its own counts, and a complete listing drops those of events Proton no longer has`() {
        val prefs = FakePrefs()
        EventDownloadStrikes(prefs, account, CAL).apply { failed(EVENT_A); failed(EVENT_B); save(null) }
        EventDownloadStrikes(prefs, account, OTHER_CAL).apply { failed(EVENT_A); save(null) }
        assertEquals(mapOf(EVENT_A to 1, EVENT_B to 1), EventDownloadFailures.strikesOf(prefs, account, CAL))
        // CAL's next complete listing has only EVENT_B: EVENT_A's count goes, OTHER_CAL's stays.
        EventDownloadStrikes(prefs, account, CAL).save(setOf(EVENT_B))
        assertEquals(mapOf(EVENT_B to 1), EventDownloadFailures.strikesOf(prefs, account, CAL))
        assertEquals(mapOf(EVENT_A to 1), EventDownloadFailures.strikesOf(prefs, account, OTHER_CAL))
        // An incomplete listing drops nothing.
        EventDownloadStrikes(prefs, account, CAL).save(null)
        assertEquals(mapOf(EVENT_B to 1), EventDownloadFailures.strikesOf(prefs, account, CAL))
        // Nothing changed: nothing written.
        val before = prefs.getString(SyncPreferences.eventDownloadStrikesKey(account), null)
        EventDownloadStrikes(prefs, account, CAL).save(setOf(EVENT_B))
        assertEquals(before, prefs.getString(SyncPreferences.eventDownloadStrikesKey(account), null))
    }

    @Test
    fun `the stored list reads back what it wrote, drops what it cannot read, and never stores an id it cannot hold`() {
        val strikes = mapOf((CAL to EVENT_A) to 2, (OTHER_CAL to EVENT_B) to 1)
        assertEquals(strikes, EventDownloadFailures.parse(EventDownloadFailures.format(strikes)))
        assertEquals(mapOf((CAL to EVENT_A) to 2), EventDownloadFailures.parse("$CAL|$EVENT_A:2,garbage,|x:1,c|:1,c|e:0,c|e:x"))
        assertTrue(EventDownloadFailures.parse(null).isEmpty())
        val prefs = FakePrefs()
        val odd = EventDownloadStrikes(prefs, account, CAL)
        // An id with a separator in it cannot be stored: every failure of it is its first.
        assertEquals(1, odd.failed("odd,id"))
        assertEquals(1, odd.failed("odd,id"))
        assertEquals(1, odd.failed("odd|id"))
        assertFalse(EventDownloadFailures.countable(""))
        assertFalse(EventDownloadFailures.countable("a b"))
        assertTrue(EventDownloadFailures.countable(EVENT_A))
    }

    @Test
    fun `counts saved from several calendars at once are all kept`() {
        val prefs = FakePrefs()
        val calendars = (1..6).map { "Y2FsLTA$it" }
        val threads = calendars.map { cal ->
            Thread { repeat(20) { EventDownloadStrikes(prefs, account, cal).apply { failed(EVENT_A); save(null) } } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        for (cal in calendars) assertEquals(cal, mapOf(EVENT_A to 20), EventDownloadFailures.strikesOf(prefs, account, cal))
    }

    @Test
    fun `the counts belong to their account, go with a removal, move with a rename, and never travel`() {
        val key = SyncPreferences.eventDownloadStrikesKey(account)
        assertEquals("event_download_strikes_$account", key)
        assertTrue(SyncPreferences.ACCOUNT_SCOPED_PREFIXES.contains("event_download_strikes_"))
        assertEquals(listOf(account), SyncPreferences.accountNamesOfKey(key))
        assertEquals(mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf("other@example.test")))
        assertEquals(SyncPreferences.eventDownloadStrikesKey("renamed"), SyncPreferences.renamedAccountKey(key, account, "renamed"))
        assertFalse(BackupSettings.isExportable(key))
        for (prefix in SyncPreferences.ACCOUNT_SCOPED_PREFIXES.filter { it != "event_download_strikes_" }) {
            assertTrue(prefix, !prefix.startsWith("event_download_strikes_") && !"event_download_strikes_".startsWith(prefix))
        }
    }

    // ---- Where it is wired --------------------------------------------------------------------------------------------

    @Test
    fun `a write that fails is counted, fails its first runs with a reason and keeps the cursor unsaved`() {
        val apply = squash(code(body("private suspend fun applyFetchedEvents(")))
        // One catch, whose handler tells the failures apart: each clause cost this suspend function some 1,800 dex units.
        assertTrue(apply, apply.contains(
            "} catch (e: Throwable) { noteEventFailure(account, calInfo, calLogName, event, e, syncResult, ctx) }"
        ))
        assertEquals(apply, 1, Regex(Regex.escape("catch (")).findAll(apply).count())
        val failure = squash(code(body("private fun noteEventFailure(")))
        // A cancelled run is no failure of the event; the 2.2.9 rule for an event that does not decrypt stays as it was;
        // any other Error goes on up, as before.
        assertTrue(failure, failure.contains(
            "when (e) { is kotlinx.coroutines.CancellationException -> throw e " +
                // An edit the user made meanwhile, found right before the write, is no failure either (round 11).
                "is RowEditedMeanwhile -> leaveEditMadeMeanwhile(calLogName, event, e.rowId, ctx) " +
                "is me.proton.sync.crypto.EventDecryptionIncomplete -> noteUndecryptableEvent(account, calInfo, event.id, e, syncResult, ctx) " +
                "is Exception, is NotImplementedError -> noteEventNotWritten(account, calInfo, calLogName, event, e, syncResult, ctx) " +
                "else -> throw e }"
        ))
        // Nothing is skipped without a word any more.
        assertFalse(apply, apply.contains("numSkippedEntries"))
        assertFalse(apply, apply.contains("?: continue"))
        // Both ways an event comes down forget its count; the counts are written once, at the end.
        assertEquals(apply, 2, Regex(Regex.escape("ctx.strikes.succeeded(event.id)")).findAll(apply).count())
        assertTrue(apply, apply.trimEnd().endsWith("ctx.strikes.save(ctx.knownIds) return backfilledReminders"))
        val note = squash(code(body("private fun noteEventNotWritten(")))
        assertTrue(note, note.contains("val strikes = ctx.strikes.failed(event.id) if (!EventDownloadFailures.failsRun(strikes)) {"))
        assertTrue(note, note.contains("synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ } return }"))
        assertTrue(note, note.contains(
            "synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ } ctx.retryFailed.set(true) " +
                "SyncUtils.recordSwallowedFailure(\"calendar\", account.name, EventDownloadFailures.writeReason(calInfo.id), e)"
        ))
        // Text without a VEVENT is a failed write now, not a silent drop.
        val parse = squash(code(body("private fun decryptAndParseVEvent(")))
        assertTrue(parse, parse.contains("throw UnparseableEventException(\"no VEVENT\")"))
        assertFalse(parse, parse.contains("return null"))
        // Off the suspend functions, for the ART limits.
        assertFalse(adapter.contains("suspend fun noteEventNotWritten(") || adapter.contains("suspend fun noteFailedEventGets(") ||
            adapter.contains("suspend fun noteEventFailure("))
    }

    @Test
    fun `a failed GET is reported, and one given up on no longer holds the deletions and the cursor back`() {
        val sync = squash(code(body("private suspend fun syncCalendarEvents(")))
        assertTrue(sync, sync.contains(
            "val downloadStrikes = downloadStrikesOf(prefs, account, calInfo, fetch) " +
                "val fetchHadFailures = fetch.hadFailures && noteFailedEventGets(account, calInfo, fetch, syncResult, downloadStrikes)"
        ))
        assertTrue(sync, sync.contains("strikes = downloadStrikes, knownIds = if (fetchHadFailures) null else serverEventIds"))
        // The deletion pass and the cursor read that, as before.
        assertTrue(sync, sync.contains("serverEventIds, existingEventMappings, fetchHadFailures, androidCalId, calInfo.id, isExternalCalendar,"))
        // With B-012's and B-113's retryCalendar beside it since the 2.2.10 merge.
        assertTrue(sync, sync.contains("val triesAgain = fetchHadFailures || applyCtx.retryUndecryptable.get() || applyCtx.retryCalendar.get() || applyCtx.retryFailed.get() ") && sync.contains("fetch.cursor ?: currentModelEventId, triesAgain,"))
        val gets = squash(code(body("private fun noteFailedEventGets(")))
        assertTrue(gets, gets.contains("var incomplete = fetch.idsIncomplete"))
        // A GET that threw is judged with how many of the fetch threw: several are a fault no event is given up for.
        assertTrue(gets, gets.contains(
            "val thrown = fetch.failedGets.count { it.httpCode == null } for (f in fetch.failedGets) {"
        ))
        assertTrue(gets, gets.contains("val fails = when (EventDownloadFailures.classify(f, thrown)) {"))
        assertTrue(gets, gets.contains("EventDownloadFailures.GetFailure.TRANSIENT -> true"))
        assertTrue(gets, gets.contains("val n = strikes.failed(f.eventId) EventDownloadFailures.failsRun(n)"))
        assertTrue(gets, gets.contains(
            "if (!fails) continue incomplete = true"
        ))
        assertTrue(gets, gets.contains(
            "SyncUtils.recordSwallowedFailure(\"calendar\", account.name, EventDownloadFailures.getReason(calInfo.id, f.httpCode), f.cause)"
        ))
        // Every GET of an event goes through the one helper, which keeps why it failed.
        val all = squash(code(adapter))
        assertEquals(all, 4, Regex(Regex.escape("getEventOrNote(account, calInfo, ")).findAll(all).count())
        assertFalse(all, all.contains("failedGets.incrementAndGet()"))
        val get = squash(code(body("private suspend fun getEventOrNote(")))
        assertTrue(get, get.contains(
            "failures.add(EventDownloadFailures.FailedGet(eventId, r.code(), ProtonApiError.parse(body)?.first, null))"
        ))
        assertTrue(get, get.contains("failures.add(EventDownloadFailures.FailedGet(eventId, null, null, e))"))
    }

    // ---- The lasting notice (2.2.10, B-017) ---------------------------------------------------------------------------

    private val post = ContactDeletionFailures.Notice.POST
    private val cancel = ContactDeletionFailures.Notice.CANCEL
    private val keep = ContactDeletionFailures.Notice.KEEP

    /** The notice settled as noticeUndownloadedEvents settles it, after every calendar of the run saved its counts. */
    private fun settle(
        prefs: FakePrefs,
        shown: Boolean,
        synced: Set<String> = setOf(CAL, OTHER_CAL),
        accountName: String = account
    ): ContactDeletionFailures.Notice {
        EventDownloadFailures.retainCalendars(prefs, accountName, synced)
        val now = EventDownloadFailures.givenUp(prefs, accountName)
        val notice = EventDownloadFailures.notice(EventDownloadFailures.noticedIds(prefs, accountName), now) { shown }
        EventDownloadFailures.rememberNoticed(prefs, accountName, now)
        return notice
    }

    /** One calendar sync in which [eventId] of [calendar] fails ([fails]) or comes down, then the notice settled. */
    private fun syncWithNotice(
        prefs: FakePrefs,
        eventId: String,
        fails: Boolean,
        shown: Boolean,
        calendar: String = CAL
    ): ContactDeletionFailures.Notice {
        val strikes = EventDownloadStrikes(prefs, account, calendar)
        if (fails) strikes.failed(eventId) else strikes.succeeded(eventId)
        strikes.save(null)
        return settle(prefs, shown)
    }

    @Test
    fun `the notice is posted at an event's third failure, left as it is, and withdrawn once the event comes down`() {
        val prefs = FakePrefs()
        // The first two fail their runs, which say so: nothing to notice yet. The third, the last run that fails for it,
        // posts the notice, which later runs leave as it is, shown or dismissed.
        assertEquals(listOf(cancel, cancel, post), List(3) { syncWithNotice(prefs, EVENT_A, fails = true, shown = false) })
        assertEquals(setOf(EventDownloadFailures.noticeKey(CAL, EVENT_A)), EventDownloadFailures.noticedIds(prefs, account))
        assertEquals(listOf(keep, keep, keep), List(3) { syncWithNotice(prefs, EVENT_A, fails = true, shown = it == 0) })
        // It comes down: its count goes, and with it the notice.
        assertEquals(cancel, syncWithNotice(prefs, EVENT_A, fails = false, shown = true))
        assertFalse(prefs.contains(SyncPreferences.eventDownloadNoticedKey(account)))
        // Failing again from the start, it is reported by failed runs again, and named at its third failure.
        assertEquals(listOf(cancel, cancel, post), List(3) { syncWithNotice(prefs, EVENT_A, fails = true, shown = false) })
    }

    @Test
    fun `a second event updates the one notice, even after a dismissal, and one that leaves updates it while shown`() {
        val prefs = FakePrefs()
        repeat(3) { syncWithNotice(prefs, EVENT_A, fails = true, shown = false) }
        // EVENT_B of the other calendar: its first two failures leave the notice; its third posts it again, naming both
        // calendars, although the user dismissed it.
        assertEquals(List(2) { keep }, List(2) { syncWithNotice(prefs, EVENT_B, fails = true, shown = false, calendar = OTHER_CAL) })
        assertEquals(post, syncWithNotice(prefs, EVENT_B, fails = true, shown = false, calendar = OTHER_CAL))
        val both = setOf(EventDownloadFailures.noticeKey(CAL, EVENT_A), EventDownloadFailures.noticeKey(OTHER_CAL, EVENT_B))
        assertEquals(both, EventDownloadFailures.noticedIds(prefs, account))
        assertEquals(listOf(CAL, OTHER_CAL), EventDownloadFailures.calendarsOf(both, listOf(CAL, OTHER_CAL)))
        // EVENT_A comes down while the notice is up: brought up to date, naming the other calendar alone.
        assertEquals(post, syncWithNotice(prefs, EVENT_A, fails = false, shown = true))
        assertEquals(listOf(OTHER_CAL), EventDownloadFailures.calendarsOf(EventDownloadFailures.givenUp(prefs, account), listOf(CAL, OTHER_CAL)))
        assertEquals(keep, settle(prefs, shown = true))
        // Proton's next complete listing of OTHER_CAL no longer has EVENT_B: gone, and the notice with it.
        EventDownloadStrikes(prefs, account, OTHER_CAL).save(setOf(EVENT_A))
        assertEquals(cancel, settle(prefs, shown = true))
    }

    @Test
    fun `a calendar the account no longer syncs takes its counts, and its part of the notice, with it`() {
        val prefs = FakePrefs()
        repeat(3) { syncWithNotice(prefs, EVENT_A, fails = true, shown = false) }
        EventDownloadStrikes(prefs, account, OTHER_CAL).apply { failed(EVENT_B); save(null) }
        // CAL removed on Proton, or a subscribed one while "Include external calendars" is off: never synced again.
        assertEquals(cancel, settle(prefs, shown = true, synced = setOf(OTHER_CAL)))
        assertEquals(emptyMap<String, Int>(), EventDownloadFailures.strikesOf(prefs, account, CAL))
        assertEquals(mapOf(EVENT_B to 1), EventDownloadFailures.strikesOf(prefs, account, OTHER_CAL))
        // Nothing goes: nothing written.
        val before = prefs.getString(SyncPreferences.eventDownloadStrikesKey(account), null)
        EventDownloadFailures.retainCalendars(prefs, account, setOf(OTHER_CAL, CAL))
        assertTrue(prefs.getString(SyncPreferences.eventDownloadStrikesKey(account), null) === before)
        // The last one goes: the key too.
        EventDownloadFailures.retainCalendars(prefs, account, emptySet())
        assertFalse(prefs.contains(SyncPreferences.eventDownloadStrikesKey(account)))
    }

    @Test
    fun `the notice names each calendar once, in Proton's order, and one Proton no longer lists last`() {
        val now = setOf("Yi|e1", "YQ|e2", "YQ|e3", "eg|e4", "YW|e5")
        assertEquals(listOf("YQ", "Yi", "YW", "eg"), EventDownloadFailures.calendarsOf(now, listOf("YQ", "Yi")))
        assertEquals(emptyList<String>(), EventDownloadFailures.calendarsOf(emptySet(), listOf("YQ")))
        assertEquals("YQ", EventDownloadFailures.calendarOf(EventDownloadFailures.noticeKey("YQ", "e2")))
        // Given up from the third failure on, never before.
        val prefs = FakePrefs()
        prefs.values[SyncPreferences.eventDownloadStrikesKey(account)] = "$CAL|$EVENT_A:2,$CAL|$EVENT_B:3,$OTHER_CAL|$EVENT_A:9"
        assertEquals(setOf("$CAL|$EVENT_B", "$OTHER_CAL|$EVENT_A"), EventDownloadFailures.givenUp(prefs, account))
    }

    @Test
    fun `what the notice named belongs to its account, goes with a removal, and is written only when it changes`() {
        val key = SyncPreferences.eventDownloadNoticedKey(account)
        assertEquals("event_download_noticed_$account", key)
        assertTrue(SyncPreferences.ACCOUNT_SCOPED_PREFIXES.contains("event_download_noticed_"))
        assertEquals(listOf(account), SyncPreferences.accountNamesOfKey(key))
        // A removed account's goes with its other keys, so a re-added account of the same name names nothing old.
        assertEquals(mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf("other@example.test")))
        assertEquals(emptyMap<String, String>(), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf(account)))
        assertEquals(SyncPreferences.eventDownloadNoticedKey("renamed"), SyncPreferences.renamedAccountKey(key, account, "renamed"))
        assertFalse(BackupSettings.isExportable(key))
        for (prefix in SyncPreferences.ACCOUNT_SCOPED_PREFIXES.filter { it != "event_download_noticed_" }) {
            assertTrue(prefix, !prefix.startsWith("event_download_noticed_") && !"event_download_noticed_".startsWith(prefix))
        }
        val prefs = FakePrefs()
        EventDownloadFailures.rememberNoticed(prefs, account, emptySet())
        assertFalse(prefs.contains(key))
        EventDownloadFailures.rememberNoticed(prefs, account, setOf("$OTHER_CAL|$EVENT_B", "$CAL|$EVENT_A"))
        assertEquals("$CAL|$EVENT_A,$OTHER_CAL|$EVENT_B", prefs.getString(key, null))
        val stored = prefs.getString(key, null)
        EventDownloadFailures.rememberNoticed(prefs, account, setOf("$CAL|$EVENT_A", "$OTHER_CAL|$EVENT_B"))
        assertTrue(prefs.getString(key, null) === stored)
        assertEquals(emptySet<String>(), EventDownloadFailures.noticedIds(prefs, "event-download-b@example.test"))
        prefs.values[key] = "$CAL|$EVENT_A,garbage,, $OTHER_CAL|$EVENT_B "
        assertEquals(setOf("$CAL|$EVENT_A", "$OTHER_CAL|$EVENT_B"), EventDownloadFailures.noticedIds(prefs, account))
        EventDownloadFailures.forgetNoticed(prefs, account)
        assertFalse(prefs.contains(key))
    }

    @Test
    fun `an account renamed takes the notice down, the next sync posts it under the new name, and a dismissed one stays dismissed`() {
        val renamed = "event-download-renamed@example.test"
        fun moved(prefs: FakePrefs) {
            for ((key, value) in HashMap(prefs.values)) {
                val to = SyncPreferences.renamedAccountKey(key, account, renamed) ?: continue
                prefs.values.remove(key)
                prefs.values[to] = value
            }
        }
        // Shown at the rename: renameParentAccount takes it down under the old name and forgets what it named there, then
        // the preferences move; the next sync under the new name posts it again from the moved counts.
        val shownAtRename = FakePrefs()
        repeat(3) { syncWithNotice(shownAtRename, EVENT_A, fails = true, shown = true) }
        EventDownloadFailures.forgetNoticed(shownAtRename, account)
        moved(shownAtRename)
        assertEquals(setOf("$CAL|$EVENT_A"), EventDownloadFailures.givenUp(shownAtRename, renamed))
        assertEquals(post, settle(shownAtRename, shown = false, accountName = renamed))
        assertEquals(keep, settle(shownAtRename, shown = true, accountName = renamed))
        // Dismissed before the rename: what it named moves too, and the next sync leaves it dismissed.
        val dismissed = FakePrefs()
        repeat(3) { syncWithNotice(dismissed, EVENT_A, fails = true, shown = false) }
        moved(dismissed)
        assertEquals(keep, settle(dismissed, shown = false, accountName = renamed))
        // And the source: taken down before the preferences move, at a rename and at a removal, and nowhere else.
        val app = squash(code(File("src/main/java/me/proton/sync/ProtonSyncApp.kt").readText().replace("\r\n", "\n")))
        val rename = app.substringAfter("fun renameParentAccount(").substringBefore("renameAccountInPrefs(oldParent.name, desired)")
        val takenDown = "if (SyncNotificationHelper.isEventDownloadsFailedShown(this, oldParent.name)) { " +
            "SyncNotificationHelper.cancelEventDownloadsFailed(this, oldParent.name) " +
            "me.proton.sync.calendar.EventDownloadFailures.forgetNoticed(prefsForHolds, oldParent.name) }"
        assertTrue(rename, rename.contains(takenDown))
        assertTrue(rename, rename.indexOf(takenDown) < rename.indexOf("return try {"))
        val removal = app.substringAfter("private fun forgetRemovedAccounts(").substringBefore("private fun renameAccountInPrefs(")
        assertTrue(removal, removal.substringAfter("for (name in stale) {").contains("SyncNotificationHelper.cancelEventDownloadsFailed(this, name)"))
        assertEquals(app, 2, Regex(Regex.escape("SyncNotificationHelper.cancelEventDownloadsFailed(")).findAll(app).count())
    }

    @Test
    fun `a path that takes the calendar data off the phone takes the notice down, and a sync posts it again while it is true`() {
        // Review finding RV-DOWNLOAD-NOTICE of the round-2 merge (RemoteDeletionGuard.forgetHolds): with calendar sync
        // switched off and its events removed, no sync settled the notice, which stayed up naming calendars the phone no
        // longer had. Taken down there, what it named forgotten, its counts kept: they name Proton's calendars and events.
        val prefs = FakePrefs()
        repeat(3) { syncWithNotice(prefs, EVENT_A, fails = true, shown = true) }
        EventDownloadFailures.forgetNoticed(prefs, account)
        assertEquals(setOf("$CAL|$EVENT_A"), EventDownloadFailures.givenUp(prefs, account))
        // Switched on again: the event still does not come down, so the notice comes back, with no failed run for it.
        assertEquals(post, syncWithNotice(prefs, EVENT_A, fails = true, shown = false))
        assertFalse(EventDownloadFailures.failsRun(EventDownloadFailures.strikesOf(prefs, account, CAL).getValue(EVENT_A)))
        // Comes down instead: nothing to post, nothing left.
        val other = FakePrefs()
        repeat(3) { syncWithNotice(other, EVENT_A, fails = true, shown = true) }
        EventDownloadFailures.forgetNoticed(other, account)
        assertEquals(cancel, syncWithNotice(other, EVENT_A, fails = false, shown = false))
        assertEquals(emptySet<String>(), EventDownloadFailures.givenUp(other, account))
        // A calendar no longer synced loses its counts at that sync, so it is not named again.
        val gone = FakePrefs()
        repeat(3) { syncWithNotice(gone, EVENT_A, fails = true, shown = true) }
        EventDownloadFailures.forgetNoticed(gone, account)
        assertEquals(cancel, settle(gone, shown = false, synced = setOf(OTHER_CAL)))
        // Wired where every wipe drops its holds, under the calendar's own type.
        val guard = squash(code(File("src/main/java/me/proton/sync/RemoteDeletionGuard.kt").readText().replace("\r\n", "\n")))
        val calendar = guard.substringAfter("private fun forgetRemovalFailures(").substringAfter("TYPE_CALENDAR -> {").substringBefore("TYPE_CONTACTS -> {")
        assertTrue(calendar, calendar.contains(
            "me.proton.sync.calendar.EventDownloadFailures.forgetNoticed(p, a) SyncNotificationHelper.cancelEventDownloadsFailed(c, a)"
        ))
    }

    @Test
    fun `the notice is settled once every calendar saved its counts, and names calendars, never in the log`() {
        val perform = squash(code(body("private suspend fun performCalendarSync(")))
        val settled = perform.indexOf(
            "noticeUndownloadedEvents(account.name, shown, jobs, existingCalMappings)"
        )
        assertTrue(perform, settled > perform.indexOf("}.awaitAll() }"))
        assertTrue(perform, settled < perform.indexOf("applyConfirmedRemoteDeletions("))
        assertEquals(perform, 1, Regex(Regex.escape("noticeUndownloadedEvents(")).findAll(perform).count())
        val notice = squash(code(body("private fun noticeUndownloadedEvents(")))
        assertTrue(notice, notice.contains(
            "val prefs = PreferenceManager.getDefaultSharedPreferences(context) " +
                "val synced = calendars.map { it.id } " +
                "EventDownloadFailures.retainCalendars(prefs, accountName, synced.toSet()) " +
                // With the series the bulk-deletion restore awaits in those calendars (AwaitedSeries, R7-CALDL-REV-1).
                "AwaitedSeries.retainCalendars(prefs, accountName, synced.toSet()) " +
                "val now = EventDownloadFailures.givenUp(prefs, accountName) " +
                "val notice = EventDownloadFailures.notice(EventDownloadFailures.noticedIds(prefs, accountName), now) { " +
                "SyncNotificationHelper.isEventDownloadsFailedShown(context, accountName) }"
        ))
        assertTrue(notice, notice.contains(
            "if (notice == me.proton.sync.contacts.ContactDeletionFailures.Notice.CANCEL) { " +
                "SyncNotificationHelper.cancelEventDownloadsFailed(context, accountName) }"
        ))
        assertTrue(notice, notice.contains(
            "SyncNotificationHelper.notifyEventDownloadsFailed( context, accountName, " +
                "EventDownloadFailures.calendarsOf(now, synced).map { id ->"
        ))
        // What it names is kept last, whatever it decided; calendar names never reach the log.
        assertTrue(notice, notice.trimEnd().endsWith("EventDownloadFailures.rememberNoticed(prefs, accountName, now)"))
        assertFalse(notice, notice.contains("SyncLog"))
        assertFalse(adapter.contains("suspend fun noticeUndownloadedEvents("))
        // The rule is the contacts' own.
        val rule = squash(code(File("src/main/java/me/proton/sync/calendar/EventDownloadFailures.kt").readText().replace("\r\n", "\n")))
        assertTrue(rule, rule.contains(
            "fun notice(noticed: Set<String>, now: Set<String>, shown: () -> Boolean): ContactDeletionFailures.Notice = " +
                "ContactDeletionFailures.noticeOf(noticed, now, shown)"
        ))
        // The notification: its own strings, silent, gated like the other calendar failure notices, counts in the log only.
        val helper = squash(code(File("src/main/java/me/proton/sync/SyncNotificationHelper.kt").readText().replace("\r\n", "\n")))
        val post = helper.substringAfter("fun notifyEventDownloadsFailed(").substringBefore("fun isEventDownloadsFailedShown(")
        assertTrue(post, post.contains("SyncPreferences.notifySyncFailureKey(\"calendar\", accountName), true"))
        assertTrue(post, post.contains("R.string.notification_events_download_failed_title"))
        assertTrue(post, post.contains("R.string.notification_events_download_failed_summary, accountName"))
        assertTrue(post, post.contains(".setSilent(true)"))
        // What each log line says of the calendars is how many there are.
        val logged = calls(post, "SyncLog.")
        assertEquals(post, 4, logged.size)
        for (call in logged) {
            assertFalse(call, call.contains("lines") || call.contains("summary") || Regex("calendars(?!\\.size)").containsMatchIn(call))
        }
    }

    /** Every call in [text] that starts with [prefix], up to its closing parenthesis. */
    private fun calls(text: String, prefix: String): List<String> {
        val out = ArrayList<String>()
        var i = text.indexOf(prefix)
        while (i >= 0) {
            var j = text.indexOf('(', i)
            var depth = 0
            while (j < text.length) {
                if (text[j] == '(') depth++
                if (text[j] == ')' && --depth == 0) break
                j++
            }
            out.add(text.substring(i, minOf(j + 1, text.length)))
            i = text.indexOf(prefix, j)
        }
        return out
    }

    @Test
    fun `the notice's strings are in every language, with the account as their only argument`() {
        val languages = listOf("", "-bg", "-cs", "-da", "-de", "-el", "-es", "-et", "-fi", "-fr", "-ga", "-hr", "-hu", "-it", "-lt",
            "-lv", "-mt", "-nb", "-nl", "-pl", "-pt", "-ro", "-sk", "-sl", "-sv")
        for (lang in languages) {
            val xml = File("src/main/res/values$lang/strings.xml").readText()
            for (name in listOf("notification_events_download_failed_title", "notification_events_download_failed_summary")) {
                val text = Regex("<string name=\"$name\">([^<]*)</string>").find(xml)?.groupValues?.get(1)
                assertTrue("$lang $name", !text.isNullOrBlank())
                assertFalse("$lang $name", text!!.contains('\u2013') || text.contains('\u2014'))
                assertFalse("$lang $name", Regex("(?<!\\\\)'").containsMatchIn(text))
                val args = Regex("%\\d\\$[sd]").findAll(text).map { it.value }.toList()
                assertEquals("$lang $name", if (name.endsWith("summary")) listOf("%1\$s") else emptyList<String>(), args)
            }
        }
    }
}
