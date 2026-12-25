package me.proton.sync.calendar

import me.proton.sync.NetworkCause
import me.proton.sync.R
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import me.proton.sync.contacts.ContactDeletionFailures
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * 2.2.10, B-018 for the calendar: an event Proton no longer has that this phone could not remove. Until 2.2.10 a log
 * line, tried again only when its calendar's pass next ran, while every sync reported success. Now its first three
 * failures fail their run with a reason and keep the calendar's cursor unsaved, and from the third on a lasting notice
 * names the event, as B-018 did for contacts (ContactRemovalFailures). With it, "Delete from phone" kept for exactly the
 * events it confirmed until each is removed (related to B-020). Made-up accounts and ids only.
 */
class EventRemovalFailuresTest {

    private val account = "removal-cal@example.test"

    private val adapter: String by lazy {
        File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")
    }

    /** [text] without KDoc, block comment lines and line comments. */
    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String, text: String = adapter): String {
        assertTrue("$signature not found", text.contains(signature))
        return text.substringAfter(signature).substringBefore("\n    }\n")
    }

    /** One failed removal of [id]: whether its run fails (reportEventRemovalFailed's rule). */
    private fun fail(prefs: FakePrefs, id: String): Boolean =
        EventRemovalFailures.failsRun(EventRemovalFailures.recordFailure(prefs, account, id))

    /**
     * The end of a sync, as noticeFailedEventRemovals runs it: [stillMapped] keep their counts unless [kept], and the
     * notice's verdict.
     */
    private fun settle(
        prefs: FakePrefs,
        stillMapped: Set<String>,
        shown: Boolean,
        kept: Set<String> = emptySet()
    ): ContactDeletionFailures.Notice {
        EventRemovalFailures.retainStillToRemove(prefs, account, stillMapped, kept)
        val now = EventRemovalFailures.givenUp(prefs, account)
        val verdict = EventRemovalFailures.notice(EventRemovalFailures.noticedIds(prefs, account), now) { shown }
        EventRemovalFailures.rememberNoticed(prefs, account, now)
        return verdict
    }

    @Test
    fun `a removal that keeps failing fails its first three syncs only, and starts again once it went`() {
        val prefs = FakePrefs()
        assertEquals(3, EventRemovalFailures.MAX_REPORTED_FAILURES)
        assertEquals(listOf(true, true, true) + List(5) { false }, List(8) { fail(prefs, "evA==") })
        // Each event has its own count, and each account its own.
        assertTrue(fail(prefs, "evB=="))
        assertEquals(1, EventRemovalFailures.recordFailure(prefs, "other@example.test", "evA=="))
        // Removed at last (its mapping names no row at the end of the sync), or no longer to be removed: forgotten, so a
        // later failure is reported again.
        EventRemovalFailures.retainStillToRemove(prefs, account, mappedToRow = setOf("evB=="), kept = emptySet())
        assertTrue(fail(prefs, "evA=="))
        assertEquals(mapOf("evA==" to 1, "evB==" to 1), EventRemovalFailures.counts(prefs, account))
        // An id the list cannot hold is never stored, so each of its failures fails its run.
        assertEquals(1, EventRemovalFailures.recordFailure(prefs, account, "bad,id"))
        assertEquals(1, EventRemovalFailures.recordFailure(prefs, account, "bad,id"))
        assertFalse(EventRemovalFailures.failsRun(0))
    }

    @Test
    fun `the lasting notice comes at the third failure, follows the list, and goes once none is left`() {
        val prefs = FakePrefs()
        val post = ContactDeletionFailures.Notice.POST
        val keep = ContactDeletionFailures.Notice.KEEP
        val cancel = ContactDeletionFailures.Notice.CANCEL
        val verdicts = List(5) { fail(prefs, "e1"); settle(prefs, setOf("e1"), shown = it >= 3) }
        assertEquals(listOf(cancel, cancel, post, keep, keep), verdicts)
        assertEquals(setOf("e1"), EventRemovalFailures.noticedIds(prefs, account))
        // A second event joins at its third failure: posted again, naming both.
        repeat(2) { fail(prefs, "e2"); fail(prefs, "e1"); settle(prefs, setOf("e1", "e2"), shown = true) }
        fail(prefs, "e2")
        assertEquals(post, settle(prefs, setOf("e1", "e2"), shown = false))
        assertEquals(setOf("e1", "e2"), EventRemovalFailures.givenUp(prefs, account))
        // e1's mapping went (removed at last): forgotten, and the notice, still up, is brought up to date.
        assertEquals(post, settle(prefs, setOf("e2"), shown = true))
        assertEquals(setOf("e2"), EventRemovalFailures.noticedIds(prefs, account))
        // Nothing left: withdrawn, and nothing is kept.
        assertEquals(cancel, settle(prefs, emptySet(), shown = true))
        assertFalse(prefs.contains(SyncPreferences.eventRemoveStrikesKey(account)))
        assertFalse(prefs.contains(SyncPreferences.eventRemoveNoticedKey(account)))
        EventRemovalFailures.rememberNoticed(prefs, account, setOf("e9"))
        EventRemovalFailures.forgetNoticed(prefs, account)
        assertFalse(prefs.contains(SyncPreferences.eventRemoveNoticedKey(account)))
        // The wipe paths drop both lists (RemoteDeletionGuard.forgetHolds).
        fail(prefs, "e3")
        EventRemovalFailures.rememberNoticed(prefs, account, setOf("e3"))
        EventRemovalFailures.forgetAll(prefs, account)
        assertTrue(prefs.values.isEmpty())
    }

    @Test
    fun `a confirmed removal keeps the calendars from their skip until it is given up`() {
        val prefs = FakePrefs()
        val t = RemoteDeletionGuard.TYPE_CALENDAR
        assertEquals(emptySet<String>(), EventRemovalFailures.notGivenUp(prefs, account, emptySet()))
        assertEquals(0, RemoteDeletionGuard.unsettledCount(prefs, t, account))
        // Never tried yet: the first sync after the answer checks every calendar against Proton's list.
        RemoteDeletionGuard.addPending(prefs, t, account, setOf("e1"))
        assertEquals(1, RemoteDeletionGuard.unsettledCount(prefs, t, account))
        RemoteDeletionGuard.approve(prefs, t, account)
        assertEquals(setOf("e1"), EventRemovalFailures.notGivenUp(prefs, account, setOf("e1")))
        assertEquals(1, RemoteDeletionGuard.unsettledCount(prefs, t, account))
        repeat(2) { fail(prefs, "e1") }
        assertEquals(1, RemoteDeletionGuard.unsettledCount(prefs, t, account))
        // Given up at its third failure: the calendars take their skip again; the removal is still tried.
        fail(prefs, "e1")
        assertEquals(emptySet<String>(), EventRemovalFailures.notGivenUp(prefs, account, setOf("e1")))
        assertEquals(0, RemoteDeletionGuard.unsettledCount(prefs, t, account))
        assertEquals(setOf("e2"), EventRemovalFailures.notGivenUp(prefs, account, setOf("e1", "e2")))
        // A question waiting still counts, as before 2.2.10.
        RemoteDeletionGuard.addPending(prefs, t, account, setOf("e5", "e6"))
        assertEquals(2, RemoteDeletionGuard.unsettledCount(prefs, t, account))
    }

    @Test
    fun `the reason names no event and shows as an unexpected error`() {
        assertEquals("Could not remove an event from this phone that is no longer on Proton", EventRemovalFailures.REASON)
        val shown = SyncNotificationHelper.friendlyMessageRes(
            NetworkCause.describe(EventRemovalFailures.REASON, IllegalStateException("provider"))!!, retries = true
        )
        assertEquals(R.string.error_unexpected, shown)
    }

    @Test
    fun `the counts and the notice's list belong to their account and never travel`() {
        for (key in listOf(SyncPreferences.eventRemoveStrikesKey(account), SyncPreferences.eventRemoveNoticedKey(account))) {
            assertEquals(listOf(account), SyncPreferences.accountNamesOfKey(key))
            assertEquals(mapOf(key to account), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf("other@example.test")))
            assertEquals(emptyMap<String, String>(), SyncPreferences.keysOfRemovedAccounts(listOf(key), setOf(account)))
            assertEquals(key.replace(account, "renamed"), SyncPreferences.renamedAccountKey(key, account, "renamed"))
            assertFalse(key, BackupSettings.isExportable(key))
        }
        assertEquals("event_remove_strikes_$account", SyncPreferences.eventRemoveStrikesKey(account))
        assertEquals("event_remove_noticed_$account", SyncPreferences.eventRemoveNoticedKey(account))
    }

    @Test
    fun `the debug fault fails only the rows it names`() {
        try {
            EventRemovalFailures.debugFailing = setOf(5L)
            EventRemovalFailures.failIfDebugFault(6L)
            assertTrue(runCatching { EventRemovalFailures.failIfDebugFault(5L) }.exceptionOrNull() is IllegalStateException)
            EventRemovalFailures.debugFailing = null
            EventRemovalFailures.failIfDebugFault(5L)
        } finally {
            EventRemovalFailures.debugFailing = null
        }
        assertEquals(setOf(12L, 15L), me.proton.sync.settings.RemoteRemovalDebug.rowIds("12, 15,x,-3,0"))
    }

    // ---- A calendar, sync after sync ----------------------------------------------------------------------------------

    private fun ev(id: String) = EventIdentity(id, "uid-$id@example.test", null, "fp-$id")

    /**
     * One calendar of the account synced as CalendarSyncAdapter syncs it: the guard's sets brought in line with Proton's
     * list, the calendar's pass ([planServerDeletions], its removals and their failures) unless the calendar takes its
     * unchanged-skip, then the confirmed pass and the end-of-run settling of the counts and the lasting notice
     * (noticeFailedEventRemovals). [failing]: rows the provider will not remove. [external]: a read-only external calendar,
     * whose new [copies] Proton made under new ids are on the phone after the download.
     */
    private class CalendarPhone(mapped: Int) {
        val p = FakePrefs()
        val a = "removal-cal@example.test"
        val t = RemoteDeletionGuard.TYPE_CALENDAR
        val rows = (1..mapped).map { "e$it" }.toMutableSet()
        var failing: Set<String> = emptySet()
        var external = false
        var copies: List<EventIdentity> = emptyList()
        var questions = 0
        var failedRuns = 0
        /** Whether the last sync kept the calendar's cursor unsaved for a removal (applyServerDeletions' retry). */
        var cursorHeld = false
        /** What the end of the last sync did with the lasting notice, and whether it is up. */
        var notice: ContactDeletionFailures.Notice? = null
        var noticeShown = false

        fun removalFailed(id: String): Boolean {
            val failsRun = EventRemovalFailures.failsRun(EventRemovalFailures.recordFailure(p, a, id))
            if (failsRun) failedRuns++
            return failsRun
        }

        private fun identity(id: String) = EventIdentity(id, "uid-$id@example.test", null, "fp-$id")

        /**
         * One sync against what Proton lists ([server]). [changed]: whether the calendar changed on Proton since its
         * saved cursor. Without a change, with the cursor saved and nothing waiting to be settled
         * (RemoteDeletionGuard.unsettledCount), the calendar takes its unchanged-skip: its pass does not run.
         */
        fun sync(server: Set<String>, changed: Boolean = true) {
            RemoteDeletionGuard.adoptLegacyApproval(p, t, a)
            val skip = !changed && !cursorHeld && RemoteDeletionGuard.unsettledCount(p, t, a) == 0
            cursorHeld = false
            if (!skip) calendarPass(server)
            // The confirmed pass, skip-proof, then the end of the run.
            val confirmed = RemoteDeletionGuard.confirmedIds(p, t, a)
            val failed = HashSet<String>()
            for (id in confirmed) {
                if (id !in rows) continue
                if (id in failing) { removalFailed(id); failed += id } else rows.remove(id)
            }
            RemoteDeletionGuard.settleConfirmed(p, t, a, confirmed, failed)
            EventRemovalFailures.retainStillToRemove(p, a, rows, RemoteDeletionGuard.keptIds(p, t, a))
            val now = EventRemovalFailures.givenUp(p, a)
            notice = EventRemovalFailures.notice(EventRemovalFailures.noticedIds(p, a), now) { noticeShown }
            if (notice == ContactDeletionFailures.Notice.POST) noticeShown = true
            if (notice == ContactDeletionFailures.Notice.CANCEL) noticeShown = false
            EventRemovalFailures.rememberNoticed(p, a, now)
        }

        /** As applyServerDeletions runs the plan: replaced and out of range removed at once, held, removed now. */
        private fun calendarPass(server: Set<String>) {
            RemoteDeletionGuard.prunePending(p, t, a, server)
            RemoteDeletionGuard.pruneKept(p, t, a, server)
            RemoteDeletionGuard.pruneConfirmed(p, t, a, server)
            val kept = RemoteDeletionGuard.keptIds(p, t, a)
            val vanished = rows.filter { it !in server && it !in kept }.toSet()
            EventRemovalFailures.retain(p, a) { it !in rows || it in vanished }
            val plan = planServerDeletions(
                vanished.map { identity(it) }, copies, external, emptySet(),
                RemoteDeletionGuard.pendingIds(p, t, a), RemoteDeletionGuard.confirmedIds(p, t, a), server.size,
                rows.map { identity(it) }
            )
            removeAtOnce(plan.replaced + plan.outOfRange)
            if (plan.hold.isNotEmpty()) {
                if (!RemoteDeletionGuard.pendingIds(p, t, a).containsAll(plan.hold)) questions++
                RemoteDeletionGuard.addPending(p, t, a, plan.hold)
            }
            removeAtOnce(plan.deleteNow)
        }

        private fun removeAtOnce(ids: Set<String>) {
            for (id in ids) if (id in failing) { if (removalFailed(id)) cursorHeld = true } else rows.remove(id)
        }
    }

    @Test
    fun `a confirmed event the phone cannot remove keeps its answer and is never asked about again`() {
        val phone = CalendarPhone(mapped = 12)
        // The calendar is emptied on Proton: the whole calendar is held, one question.
        phone.sync(emptySet())
        assertEquals(1, phone.questions)
        assertEquals(12, RemoteDeletionGuard.pendingCount(phone.p, phone.t, phone.a))
        RemoteDeletionGuard.approve(phone.p, phone.t, phone.a)
        // The provider refuses one of them. In 2.2.9 the answer went with this sync, and the next one held that single
        // event again (Proton lists none, so even one is held): a new question at every sync, never removed.
        phone.failing = setOf("e1")
        phone.sync(emptySet())
        assertEquals(setOf("e1"), phone.rows)
        assertEquals(setOf("e1"), RemoteDeletionGuard.confirmedIds(phone.p, phone.t, phone.a))
        assertEquals(1, RemoteDeletionGuard.unsettledCount(phone.p, phone.t, phone.a))
        repeat(4) { phone.sync(emptySet()) }
        // Tried at every sync without asking: three failed runs (B-018's limit), then only counted, given up.
        assertEquals(1, phone.questions)
        assertEquals(0, RemoteDeletionGuard.pendingCount(phone.p, phone.t, phone.a))
        assertEquals(3, phone.failedRuns)
        assertEquals(setOf("e1"), EventRemovalFailures.givenUp(phone.p, phone.a))
        assertEquals(0, RemoteDeletionGuard.unsettledCount(phone.p, phone.t, phone.a))
        // The provider lets go: removed, the answer and the counts settled.
        phone.failing = emptySet()
        phone.sync(emptySet())
        assertEquals(emptySet<String>(), phone.rows)
        assertEquals(emptySet<String>(), RemoteDeletionGuard.confirmedIds(phone.p, phone.t, phone.a))
        assertEquals(emptyMap<String, Int>(), EventRemovalFailures.counts(phone.p, phone.a))
    }

    @Test
    fun `an event removed at once that fails holds its calendar's cursor until it is given up`() {
        val phone = CalendarPhone(mapped = 12)
        phone.failing = setOf("e3")
        // One event deleted on Proton: no question, removed at once, and the provider refuses it.
        val listed = (1..12).map { "e$it" }.toSet() - "e3"
        val held = List(5) { phone.sync(listed); phone.cursorHeld }
        assertEquals(listOf(true, true, true, false, false), held)
        assertEquals(0, phone.questions)
        assertEquals(setOf("e3"), EventRemovalFailures.givenUp(phone.p, phone.a))
        // Proton has it again: no longer to be removed, its count goes at its calendar's pass.
        phone.sync(listed + "e3")
        assertEquals(emptyMap<String, Int>(), EventRemovalFailures.counts(phone.p, phone.a))
    }

    @Test
    fun `a kept event loses its count and leaves the lasting notice at the end of the next sync`() {
        val prefs = FakePrefs()
        repeat(3) { fail(prefs, "e1"); fail(prefs, "e2") }
        assertEquals(ContactDeletionFailures.Notice.POST, settle(prefs, setOf("e1", "e2"), shown = false))
        // e1 kept with "Keep on phone": still mapped to its row, but no longer to be removed. Its count goes, and the
        // notice, still up, is brought up to date to name e2 only.
        assertEquals(ContactDeletionFailures.Notice.POST, settle(prefs, setOf("e1", "e2"), shown = true, kept = setOf("e1")))
        assertEquals(setOf("e2"), EventRemovalFailures.noticedIds(prefs, account))
        assertEquals(mapOf("e2" to 3), EventRemovalFailures.counts(prefs, account))
        // e2 kept too: withdrawn.
        assertEquals(ContactDeletionFailures.Notice.CANCEL, settle(prefs, setOf("e1", "e2"), shown = true, kept = setOf("e1", "e2")))
        assertFalse(prefs.contains(SyncPreferences.eventRemoveStrikesKey(account)))
    }

    @Test
    fun `an event kept after its notice leaves the notice at the next sync, also when its calendar takes its skip`() {
        val phone = CalendarPhone(mapped = 20)
        phone.failing = setOf("e3")
        // One event deleted on Proton that the phone refuses to remove: three failed runs, the notice at the third.
        val all = (1..20).map { "e$it" }.toSet()
        repeat(4) { phone.sync(all - "e3") }
        assertEquals(setOf("e3"), EventRemovalFailures.givenUp(phone.p, phone.a))
        assertTrue(phone.noticeShown)
        // Ten more go on Proton: 11 of 20, held with it for the question.
        val listed = (1..10).map { "e$it" }.toSet() - "e3"
        phone.sync(listed)
        assertEquals(1, phone.questions)
        assertTrue(RemoteDeletionGuard.pendingIds(phone.p, phone.t, phone.a).contains("e3"))
        assertEquals(ContactDeletionFailures.Notice.KEEP, phone.notice)
        // "Keep on phone". Nothing waits any more, so the unchanged calendar takes its skip, and its pass, which drops a
        // kept event's count, does not run: the end of the sync drops it all the same, and the notice goes. It stayed up
        // naming the event the user had just kept, until something changed in that calendar on Proton.
        RemoteDeletionGuard.keep(phone.p, phone.t, phone.a)
        phone.sync(listed, changed = false)
        assertEquals(ContactDeletionFailures.Notice.CANCEL, phone.notice)
        assertFalse(phone.noticeShown)
        assertEquals(emptyMap<String, Int>(), EventRemovalFailures.counts(phone.p, phone.a))
        assertEquals(20, phone.rows.size)
        assertEquals(1, phone.questions)
    }

    @Test
    fun `a confirmed old copy of a feed on the phone again is tried once a sync, by the confirmed pass alone`() {
        // A subscribed calendar of 12 events that Proton lists none of for a while: all held, and confirmed.
        val phone = CalendarPhone(mapped = 12)
        phone.external = true
        phone.sync(emptySet())
        assertEquals(1, phone.questions)
        RemoteDeletionGuard.approve(phone.p, phone.t, phone.a)
        // Before the next sync Proton re-imports the feed under new ids, downloaded as new copies with the same content,
        // so every old copy is on the phone again; the provider refuses to remove one of them.
        phone.copies = (1..12).map { EventIdentity("n$it", "uid-e$it@example.test", null, "fp-e$it") }
        phone.failing = setOf("e1")
        val listed = phone.copies.map { it.protonId }.toSet()
        phone.sync(listed)
        // One try, one strike, one failed run in a sync. Removed by the calendar's pass too (as replaced), it was tried
        // twice a sync: two strikes, two failed runs, and the lasting notice a sync early.
        assertEquals(setOf("e1"), phone.rows)
        assertEquals(mapOf("e1" to 1), EventRemovalFailures.counts(phone.p, phone.a))
        assertEquals(1, phone.failedRuns)
        phone.sync(listed)
        assertEquals(mapOf("e1" to 2), EventRemovalFailures.counts(phone.p, phone.a))
        assertFalse(phone.noticeShown)
        phone.sync(listed)
        assertEquals(3, phone.failedRuns)
        assertTrue(phone.noticeShown)
        assertEquals(setOf("e1"), RemoteDeletionGuard.confirmedIds(phone.p, phone.t, phone.a))
        assertEquals(1, phone.questions)
        // The provider lets go: removed by the confirmed pass, and nothing is left.
        phone.failing = emptySet()
        phone.sync(listed)
        assertEquals(emptySet<String>(), phone.rows)
        assertEquals(ContactDeletionFailures.Notice.CANCEL, phone.notice)
        assertEquals(emptySet<String>(), RemoteDeletionGuard.confirmedIds(phone.p, phone.t, phone.a))
    }

    @Test
    fun `a removed calendar asks about what no answer covers and waits for the confirmed ones`() {
        assertEquals(RemovedCalendarStep(setOf("e1", "e2"), emptySet()), removedCalendarStep(setOf("e1", "e2"), emptySet()))
        assertEquals(RemovedCalendarStep(setOf("e2"), emptySet()), removedCalendarStep(setOf("e1", "e2"), setOf("e1", "x")))
        assertEquals(RemovedCalendarStep(emptySet(), setOf("e1", "e2")), removedCalendarStep(setOf("e1", "e2"), setOf("e1", "e2")))
        assertEquals(RemovedCalendarStep(emptySet(), emptySet()), removedCalendarStep(emptySet(), setOf("e1")))
    }

    // ---- Where it is wired --------------------------------------------------------------------------------------------

    @Test
    fun `both removal passes report a failure, and the calendar's pass keeps its cursor unsaved while one fails its run`() {
        val vanished = squash(code(body("private suspend fun deleteVanishedEvents(")))
        assertTrue(vanished, vanished.contains("} catch (e: kotlinx.coroutines.CancellationException) { throw e }"))
        assertTrue(vanished, vanished.contains("if (reportEventRemovalFailed(account.name, syncResult, protonId, e)) retry = true continue"))
        assertTrue(vanished, vanished.trimEnd().endsWith("return retry"))
        val pass = squash(code(body("private suspend fun applyServerDeletions(")))
        assertTrue(pass, pass.contains("RemoteDeletionGuard.pruneConfirmed(context, gType, account.name, serverEventIds)"))
        assertTrue(pass, pass.contains("forgetSettledRemovalFailures(account.name, existingEventMappings.keys, evToDelete.keys)"))
        assertEquals(pass, 3, Regex(Regex.escape("removalRetry = deleteVanishedEvents(")).findAll(pass).count())
        assertTrue(pass, pass.contains("if (removalRetry) removalRetryCalendars.add(removalRetryKey(account.name, protonCalendarId))"))
        // The calendar's cursor stays unsaved for it: persistModelEventId takes the mark itself, so the deletion pass's
        // call and the skip's veto in syncCalendarEvents keep their shape (its dex size).
        val persist = squash(code(body("private suspend fun persistModelEventId(")))
        val taken = persist.indexOf("val retryRemoval = removalRetryCalendars.remove(removalRetryKey(account.name, calInfo.id))")
        assertTrue(persist, taken >= 0 && taken < persist.indexOf("if (calMapping != null && (fetchHadFailures || retryRemoval)) {"))
        val sync = squash(code(body("private suspend fun syncCalendarEvents(")))
        assertTrue(sync, sync.contains("fetchHadFailures, androidCalId, calInfo.id, isExternalCalendar, fetchedRange )"))
        assertTrue(sync, sync.contains(
            "val quiet = unchanged && RemoteDeletionGuard.unsettledCount(context, RemoteDeletionGuard.TYPE_CALENDAR, account.name) == 0"
        ))

        val confirmed = squash(code(body("private suspend fun applyConfirmedRemoteDeletions(")))
        assertTrue(confirmed, confirmed.contains("val confirmed = RemoteDeletionGuard.confirmedIds(context, gType, account.name)"))
        assertTrue(confirmed, confirmed.contains("reportEventRemovalFailed(account.name, syncResult, protonId, e) failed += protonId continue"))
        assertTrue(confirmed, confirmed.contains("RemoteDeletionGuard.settleConfirmed(context, gType, account.name, confirmed, failed)"))
        assertFalse(confirmed, confirmed.contains("clearPending"))
        assertTrue(confirmed, confirmed.trimEnd().endsWith(
            "RemoteDeletionGuard.promptStoredQuestion(context, gType, account.name) settleEventRemovalFailures(account, provider)"
        ))

        val report = squash(code(body("private fun reportEventRemovalFailed(")))
        assertTrue(report, report.contains(
            "if (EventRemovalFailures.failsRun(failures)) { synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ } " +
                "SyncUtils.recordSwallowedFailure(\"calendar\", accountName, EventRemovalFailures.REASON, cause) return true }"
        ))
        val row = squash(code(body("private fun deleteEventRow(")))
        assertTrue(row, row.startsWith("provider: ContentProviderClient, account: Account, evId: Long, androidCalId: Long?): Int { EventRemovalFailures.failIfDebugFault(evId)"))
        // Plain functions: kept off the suspend functions that call them, for the ART limits.
        for (fn in listOf("reportEventRemovalFailed(", "noticeFailedEventRemovals(", "forgetSettledRemovalFailures(", "removalRetryKey(", "deleteEventRow(")) {
            assertFalse(fn, adapter.contains("suspend fun $fn"))
        }
        // A "Delete from phone" given before 2.2.10 becomes confirmed events before anything reads the question.
        val sweep = squash(code(body("private suspend fun sweepStaleDeletionHolds(")))
        assertTrue(sweep, sweep.indexOf("RemoteDeletionGuard.adoptLegacyApproval(context, gType, account.name)") in 0 until
            sweep.indexOf("val held = RemoteDeletionGuard.pendingIds(context, gType, account.name)"))
        val perform = squash(code(body("private suspend fun performCalendarSync(")))
        assertTrue(perform, perform.indexOf("sweepStaleDeletionHolds(") in 0 until perform.indexOf("fetchCalendarList("))
    }

    @Test
    fun `a removed calendar never tries its confirmed events a second time and never through Events by id`() {
        val gone = squash(code(body("private suspend fun removeCalendarsGoneFromServer(")))
        assertTrue(gone, gone.contains("val step = removedCalendarStep(nonKept, RemoteDeletionGuard.confirmedIds(context, gType, account.name))"))
        assertFalse(gone, gone.contains("CalendarContract.Events.CONTENT_URI"))
        assertFalse(gone, gone.contains("isApproved("))
        assertFalse("no strike and no failure for them here", gone.contains("syncResult.") || gone.contains("reportEventRemovalFailed("))
        // Its question is posted as stored: an answer given since the step was read leaves no prompt for no event.
        assertTrue(gone, gone.contains(
            "RemoteDeletionGuard.addPending(context, gType, account.name, step.ask) RemoteDeletionGuard.promptStoredQuestion(context, gType, account.name)"
        ))
        assertFalse(gone, gone.contains("showRemoteDeletionPrompt("))
    }

    @Test
    fun `the notice names the events by title, and an account rename or removal takes it down`() {
        val notice = squash(code(body("private fun noticeFailedEventRemovals(")))
        // The counts of events no longer mapped to a row go, and those of events the user kept, at every sync.
        assertTrue(notice, notice.contains(
            "EventRemovalFailures.retainStillToRemove( prefs, accountName, rows.keys, " +
                "RemoteDeletionGuard.keptIds(context, RemoteDeletionGuard.TYPE_CALENDAR, accountName) )"
        ))
        assertTrue(notice, notice.indexOf("retainStillToRemove(") in 0 until notice.indexOf("EventRemovalFailures.givenUp(prefs, accountName)"))
        assertTrue(notice, notice.contains(
            "SyncNotificationHelper.notifyEventRemovalsFailed( context, accountName, " +
                "now.mapNotNull { rows[it] }.map { rejectedEventTitle(localEventTitle(provider, it)) }.distinct() )"
        ))
        assertTrue(notice, notice.indexOf("EventRemovalFailures.rememberNoticed(") > notice.indexOf("notifyEventRemovalsFailed("))
        assertFalse(notice, notice.contains("SyncLog"))
        val settle = squash(code(body("private suspend fun settleEventRemovalFailures(")))
        assertTrue(settle, settle.contains("calendarEventSyncDao.mappedRows(account.name, chunk).forEach { rows[it.protonEventId] = it.androidEventId }"))

        val helper = squash(code(File("src/main/java/me/proton/sync/SyncNotificationHelper.kt").readText()))
        val post = helper.substringAfter("fun notifyEventRemovalsFailed(").substringBefore("fun isEventRemovalsFailedShown(")
        assertTrue(post, post.contains("val nId = (\"events_remove_failed_\$accountName\").hashCode()"))
        assertTrue(post, post.contains("context.getString(R.string.notification_events_remove_failed_summary, accountName)"))
        assertTrue(post, post.contains(".setContentTitle(context.getString(R.string.notification_events_remove_failed_title))"))
        assertTrue(post, post.contains("SyncPreferences.notifySyncFailureKey(\"calendar\", accountName), true"))

        val app = squash(code(File("src/main/java/me/proton/sync/ProtonSyncApp.kt").readText()))
        val rename = app.substringAfter("fun renameParentAccount(").substringBefore("renameAccountInPrefs(oldParent.name, desired)")
        assertTrue(rename, rename.contains(
            "if (SyncNotificationHelper.isEventRemovalsFailedShown(this, oldParent.name)) { " +
                "SyncNotificationHelper.cancelEventRemovalsFailed(this, oldParent.name) " +
                "me.proton.sync.calendar.EventRemovalFailures.forgetNoticed(prefsForHolds, oldParent.name) }"
        ))
        assertTrue(rename, rename.indexOf("EventRemovalFailures.forgetNoticed(") < rename.indexOf("return try {"))
        val removal = app.substringAfter("private fun forgetRemovedAccounts(").substringBefore("private fun renameAccountInPrefs(")
        assertTrue(removal, removal.substringAfter("for (name in stale) {").contains("SyncNotificationHelper.cancelEventRemovalsFailed(this, name)"))
    }

    @Test
    fun `the guard's confirmed events are left alone by the removal of older events and the churn fixture`() {
        val trim = File("src/main/java/me/proton/sync/calendar/RangeTrimPass.kt").readText()
        assertTrue(trim.contains("me.proton.sync.RemoteDeletionGuard.confirmedIds(context, t, accountName)"))
        val churn = File("src/main/java/me/proton/sync/calendar/ChurnFixture.kt").readText()
        assertTrue(churn.contains("RemoteDeletionGuard.confirmedIds(context, gType, account.name) +"))
    }

    @Test
    fun `the script's remote-removal verb sends the command the debug entry point knows`() {
        val file = File("../tools/debug/sync-debug.sh")
        Assume.assumeTrue("no debug script in this source tree", file.exists())
        val script = file.readText()
        assertTrue(script.contains("\n  remote-removal)\n"))
        assertTrue(script.contains("--es debug_command remote_removal "))
        val activity = File("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt").readText()
        assertTrue(activity.contains(
            "\"remote_removal\" -> RemoteRemovalDebug.run(applicationContext, syncDatabase, account, intent, lifecycleScope)"
        ))
        // The filter fixture's removal fault (2.2.10) reaches the approved filter removals too.
        assertTrue(script.contains("removal-fault) case \"\$4\" in on|off) ;; *) usage ;; esac ;;"))
    }

    @Test
    fun `the removal fault's comments name the verb and the class that set it, and the counts' real way out`() {
        // Review finding DA-4 (2.2.10): they named a verb and a class that never existed ("event-removal fault",
        // settings.EventRemovalDebug), and a forget no sync called; the device check followed them to nothing.
        assertTrue(File("src/main/java/me/proton/sync/settings/RemoteRemovalDebug.kt").exists())
        val failures = File("src/main/java/me/proton/sync/calendar/EventRemovalFailures.kt").readText().replace("\r\n", "\n")
        for (text in listOf(failures, body("private fun deleteEventRow("))) {
            assertTrue(text, text.contains("remote-removal <account> fault"))
            assertTrue(text, text.contains("settings.RemoteRemovalDebug"))
        }
        for (f in File("src/main/java").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }) {
            val text = f.readText()
            assertFalse(f.name, text.contains("EventRemovalDebug") || text.contains("event-removal fault"))
        }
        // A count goes through retain: at the end of every calendar sync, and at its calendar's pass.
        assertFalse(failures, failures.contains("fun forget("))
        assertTrue(failures, failures.contains("(CalendarSyncAdapter.settleEventRemovalFailures, [retainStillToRemove])"))
        assertTrue(failures, failures.contains("(CalendarSyncAdapter.forgetSettledRemovalFailures, [retain])"))
    }
}
