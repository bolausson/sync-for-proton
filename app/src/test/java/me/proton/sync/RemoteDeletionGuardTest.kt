package me.proton.sync

import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Held server-to-local deletions dropped without the question (an external calendar replaced under new ids). The keys
 * are written out on purpose: they live in the user's preferences across versions.
 */
class RemoteDeletionGuardTest {

    private val pending = "remote_del_pending_calendar_acct"
    private val count = "remote_del_count_calendar_acct"
    private val approved = "remote_del_approved_calendar_acct"

    private fun held(vararg ids: String, approve: Boolean) = FakePrefs().apply {
        values[pending] = ids.toSet()
        values[count] = ids.size
        values[approved] = approve
    }

    @Test
    fun `forgetting some held ids keeps the others and their approval`() {
        val p = held("a", "b", "c", approve = true)
        RemoteDeletionGuard.forgetPending(p, RemoteDeletionGuard.TYPE_CALENDAR, "acct", setOf("a", "x"))
        assertEquals(setOf("b", "c"), p.values[pending])
        assertEquals(2, p.values[count])
        assertEquals(true, p.values[approved])
    }

    @Test
    fun `forgetting the last held id drops the approval with it`() {
        // Otherwise the next hold, which the user never saw, would already count as approved and be deleted unasked.
        val p = held("a", "b", approve = true)
        RemoteDeletionGuard.forgetPending(p, RemoteDeletionGuard.TYPE_CALENDAR, "acct", setOf("a", "b"))
        assertFalse(p.values.containsKey(pending))
        assertFalse(p.values.containsKey(count))
        assertFalse(p.values.containsKey(approved))
    }

    @Test
    fun `ids that are not held change nothing`() {
        val p = held("a", approve = true)
        RemoteDeletionGuard.forgetPending(p, RemoteDeletionGuard.TYPE_CALENDAR, "acct", setOf("x"))
        assertEquals(setOf("a"), p.values[pending])
        assertEquals(1, p.values[count])
        assertEquals(true, p.values[approved])
        val empty = FakePrefs()
        RemoteDeletionGuard.forgetPending(empty, RemoteDeletionGuard.TYPE_CALENDAR, "acct", setOf("x"))
        assertEquals(emptyMap<String, Any?>(), empty.values)
    }

    @Test
    fun `re-keyed marks add up, and only the ones still mapped are kept`() {
        val p = FakePrefs()
        RemoteDeletionGuard.markRekeyed(p, "acct", setOf("p1", "p2"))
        RemoteDeletionGuard.markRekeyed(p, "acct", setOf("p3"))
        assertEquals(setOf("p1", "p2", "p3"), p.values["remote_del_rekeyed_calendar_acct"])
        assertEquals(setOf("p1", "p2", "p3"), RemoteDeletionGuard.rekeyedIds(p, "acct"))
        RemoteDeletionGuard.keepOnlyRekeyed(p, "acct", setOf("p2", "x"))
        assertEquals(setOf("p2"), RemoteDeletionGuard.rekeyedIds(p, "acct"))
        RemoteDeletionGuard.keepOnlyRekeyed(p, "acct", emptySet())
        assertFalse(p.values.containsKey("remote_del_rekeyed_calendar_acct"))
        assertEquals(emptySet<String>(), RemoteDeletionGuard.rekeyedIds(p, "other"))
    }

    @Test
    fun `re-keyed marks are written through before the mappings move`() {
        // The re-key moves the mappings in Room right after marking them. Written with apply(), a crash in between
        // could lose the marks, and the moved events would then be replaced like a feed's without the question.
        val p = FakePrefs()
        RemoteDeletionGuard.markRekeyed(p, "acct", setOf("p1"))
        assertEquals(1, p.commits)
        RemoteDeletionGuard.markRekeyed(p, "acct", emptySet())
        assertEquals(1, p.commits)
    }

    @Test
    fun `another account's or type's holds are untouched`() {
        val p = held("a", approve = true)
        p.values["remote_del_pending_calendar_other"] = setOf("a")
        p.values["remote_del_pending_contacts_acct"] = setOf("a")
        RemoteDeletionGuard.forgetPending(p, RemoteDeletionGuard.TYPE_CALENDAR, "acct", setOf("a"))
        assertEquals(setOf("a"), p.values["remote_del_pending_calendar_other"])
        assertEquals(setOf("a"), p.values["remote_del_pending_contacts_acct"])
    }

    private val kept = "remote_del_kept_contacts_filter_acct"
    private val filterPending = "remote_del_pending_contacts_filter_acct"

    @Test
    fun `ask again forgets only the kept ids it names`() {
        val p = FakePrefs().apply {
            values[kept] = setOf("a", "b", "c")
            values[filterPending] = setOf("x")
        }
        assertEquals(2, RemoteDeletionGuard.forgetKept(p, RemoteDeletionGuard.TYPE_CONTACTS_FILTER, "acct", setOf("a", "b", "z")))
        assertEquals(setOf("c"), p.values[kept])
        assertEquals(setOf("x"), p.values[filterPending])
    }

    @Test
    fun `ask again for every kept id removes the key`() {
        val p = FakePrefs().apply { values[kept] = setOf("a") }
        assertEquals(1, RemoteDeletionGuard.forgetKept(p, RemoteDeletionGuard.TYPE_CONTACTS_FILTER, "acct", setOf("a")))
        assertFalse(p.values.containsKey(kept))
    }

    @Test
    fun `ask again with nothing kept writes nothing`() {
        val p = FakePrefs()
        assertEquals(0, RemoteDeletionGuard.forgetKept(p, RemoteDeletionGuard.TYPE_CONTACTS_FILTER, "acct", setOf("a")))
        assertTrue(p.values.isEmpty())
    }

    @Test
    fun `the state keys are the four keys of that question only`() {
        val t = RemoteDeletionGuard.TYPE_CONTACTS_FILTER
        for (k in listOf(filterPending, "remote_del_count_contacts_filter_acct", "remote_del_approved_contacts_filter_acct", kept)) {
            assertTrue(k, RemoteDeletionGuard.isStateKey(k, t, "acct"))
        }
        for (k in listOf("remote_del_pending_contacts_acct", "remote_del_pending_contacts_filter_acct2", "contact_filter_rules_acct")) {
            assertFalse(k, RemoteDeletionGuard.isStateKey(k, t, "acct"))
        }
    }

    // ---- 2.2.10: "Delete from phone" kept for exactly the ids it confirmed until each is removed (related to B-020) ----

    private val t = RemoteDeletionGuard.TYPE_CONTACTS
    private val acct = "acct"
    private fun confirmedKey(type: String = t) = "remote_del_confirmed_${type}_$acct"

    @Test
    fun `Delete from phone confirms exactly the held ids and answers the question`() {
        val p = FakePrefs().apply {
            values["remote_del_pending_contacts_acct"] = setOf("a", "b")
            values["remote_del_count_contacts_acct"] = 2
        }
        assertEquals(2, RemoteDeletionGuard.approve(p, t, acct))
        assertEquals(setOf("a", "b"), RemoteDeletionGuard.confirmedIds(p, t, acct))
        // The question is answered: nothing waits, and no flag is left that would approve a later hold.
        assertEquals(emptySet<String>(), RemoteDeletionGuard.pendingIds(p, t, acct))
        assertFalse(p.values.containsKey("remote_del_count_contacts_acct"))
        assertFalse(p.values.containsKey("remote_del_approved_contacts_acct"))
        // A later hold is a question of its own, and a second answer adds to the confirmed ones.
        RemoteDeletionGuard.addPending(p, t, acct, setOf("c"))
        assertEquals(setOf("c"), RemoteDeletionGuard.pendingIds(p, t, acct))
        assertEquals(1, RemoteDeletionGuard.approve(p, t, acct))
        assertEquals(setOf("a", "b", "c"), RemoteDeletionGuard.confirmedIds(p, t, acct))
        // Nothing waiting: nothing confirmed, nothing written.
        assertEquals(0, RemoteDeletionGuard.approve(p, t, acct))
        assertEquals(setOf("a", "b", "c"), RemoteDeletionGuard.confirmedIds(p, t, acct))
    }

    @Test
    fun `an answered id is never held again, also by a pass that read the question before the answer`() {
        val p = FakePrefs()
        RemoteDeletionGuard.addPending(p, t, acct, setOf("a", "b"))
        RemoteDeletionGuard.approve(p, t, acct)
        // A pass that planned before the answer holds a and b again, with c: only c waits.
        RemoteDeletionGuard.addPending(p, t, acct, setOf("a", "b", "c"))
        assertEquals(setOf("c"), RemoteDeletionGuard.pendingIds(p, t, acct))
        assertEquals(1, p.values["remote_del_count_contacts_acct"])
        // The same for a kept one.
        RemoteDeletionGuard.keep(p, t, acct)
        RemoteDeletionGuard.addPending(p, t, acct, setOf("c"))
        assertEquals(emptySet<String>(), RemoteDeletionGuard.pendingIds(p, t, acct))
    }

    @Test
    fun `the card's answer confirms only the question it showed`() {
        val p = FakePrefs()
        RemoteDeletionGuard.addPending(p, t, acct, setOf("a"))
        // A sync held more between the dialog and the tap: not taken.
        RemoteDeletionGuard.addPending(p, t, acct, setOf("b"))
        assertFalse(RemoteDeletionGuard.answerIfUnchanged(p, t, acct, setOf("a"), delete = true))
        assertEquals(emptySet<String>(), RemoteDeletionGuard.confirmedIds(p, t, acct))
        assertTrue(RemoteDeletionGuard.answerIfUnchanged(p, t, acct, setOf("a", "b"), delete = true))
        assertEquals(setOf("a", "b"), RemoteDeletionGuard.confirmedIds(p, t, acct))
        assertEquals(emptySet<String>(), RemoteDeletionGuard.pendingIds(p, t, acct))
        // An answer given before 2.2.10 waits for its sync: no second answer is taken over it.
        val legacy = held("x", approve = true)
        assertFalse(RemoteDeletionGuard.answerIfUnchanged(legacy, RemoteDeletionGuard.TYPE_CALENDAR, acct, setOf("x"), delete = false))
    }

    @Test
    fun `a pass keeps the confirmations whose removal failed, and those given while it ran`() {
        val p = FakePrefs().apply { values[confirmedKey()] = setOf("a", "b", "c") }
        val seen = RemoteDeletionGuard.confirmedIds(p, t, acct)
        // Confirmed while the pass ran: kept as it is.
        p.values[confirmedKey()] = setOf("a", "b", "c", "late")
        RemoteDeletionGuard.settleConfirmed(p, t, acct, seen, stillPending = setOf("b"))
        assertEquals(setOf("b", "late"), RemoteDeletionGuard.confirmedIds(p, t, acct))
        RemoteDeletionGuard.settleConfirmed(p, t, acct, setOf("b", "late"), stillPending = emptySet())
        assertFalse(p.values.containsKey(confirmedKey()))
    }

    @Test
    fun `what waits to be settled is the question and the answers not carried out yet`() {
        val p = FakePrefs()
        RemoteDeletionGuard.addPending(p, t, acct, setOf("a", "b"))
        assertEquals(2, RemoteDeletionGuard.unsettledCount(p, t, acct))
        RemoteDeletionGuard.approve(p, t, acct)
        // Answered: the two confirmed ones still wait for their removal (for the calendar, until given up).
        assertEquals(2, RemoteDeletionGuard.unsettledCount(p, t, acct))
        RemoteDeletionGuard.settleConfirmed(p, t, acct, setOf("a", "b"), stillPending = emptySet())
        assertEquals(0, RemoteDeletionGuard.unsettledCount(p, t, acct))
    }

    @Test
    fun `a confirmed id back on Proton loses its answer`() {
        val p = FakePrefs().apply { values[confirmedKey()] = setOf("a", "b") }
        RemoteDeletionGuard.pruneConfirmed(p, t, acct, setOf("b", "x"))
        assertEquals(setOf("a"), RemoteDeletionGuard.confirmedIds(p, t, acct))
    }

    @Test
    fun `an answer given before 2_2_10 becomes confirmed ids at the next sync, once`() {
        val p = held("a", "b", approve = true)
        RemoteDeletionGuard.adoptLegacyApproval(p, RemoteDeletionGuard.TYPE_CALENDAR, acct)
        assertEquals(setOf("a", "b"), RemoteDeletionGuard.confirmedIds(p, RemoteDeletionGuard.TYPE_CALENDAR, acct))
        assertFalse(p.values.containsKey(pending))
        assertFalse(p.values.containsKey(approved))
        // Without such an answer nothing is touched: a question waiting stays a question.
        val waiting = held("c", approve = false)
        RemoteDeletionGuard.adoptLegacyApproval(waiting, RemoteDeletionGuard.TYPE_CALENDAR, acct)
        assertEquals(setOf("c"), waiting.values[pending])
        assertEquals(emptySet<String>(), RemoteDeletionGuard.confirmedIds(waiting, RemoteDeletionGuard.TYPE_CALENDAR, acct))
    }

    @Test
    fun `confirmed removals go without asking and the others are judged on their own`() {
        val gone = (1..15).map { "c$it" }
        // 12 confirmed, 3 more gone: judged against the 8 not given up, not suspicious, removed with them.
        val plan = RemoteDeletionGuard.planRemovals(gone, (1..12).map { "c$it" }.toSet(), emptySet(), serverCount = 5, mappingCount = 20)
        assertEquals(gone.toSet(), plan.remove)
        assertEquals(emptySet<String>(), plan.hold)
        // Ten more against those 8: suspicious, held; the confirmed ones still go.
        val big = RemoteDeletionGuard.planRemovals((1..18).map { "c$it" }, (1..8).map { "c$it" }.toSet(), emptySet(), 2, 20)
        assertEquals((1..8).map { "c$it" }.toSet(), big.remove)
        assertEquals((9..18).map { "c$it" }.toSet(), big.hold)
        // Proton lists nothing: everything not confirmed is held, however few.
        assertEquals(setOf("c2"), RemoteDeletionGuard.planRemovals(listOf("c1", "c2"), setOf("c1"), emptySet(), 0, 2).hold)
        assertEquals(setOf("c1"), RemoteDeletionGuard.planRemovals(listOf("c1"), setOf("c1"), emptySet(), 0, 1).remove)
    }

    @Test
    fun `a question waiting is never answered by a shrink that stopped looking suspicious`() {
        // 12 of 20 gone: held. Ten contacts were added on Proton since: 12 of 30 is no longer suspicious, but the
        // question is still waiting for its answer, so those 12 stay held; only a new small deletion goes. Until 2.2.10
        // all of them were removed without the answer.
        val held = (1..12).map { "c$it" }.toSet()
        val plan = RemoteDeletionGuard.planRemovals(held + "c40", emptySet(), held, serverCount = 17, mappingCount = 30)
        assertEquals(held, plan.hold)
        assertEquals(setOf("c40"), plan.remove)
    }

    /**
     * Contacts deleted on Proton and applied to the phone, sync after sync, as ContactsSyncAdapter.applyServerDeletions
     * runs RemoteDeletionGuard and B-018's strikes (ContactRemovalFailures): [failing] removals the provider refuses.
     */
    private class ContactsPhone(mapped: Int) {
        val p = FakePrefs()
        val rows = (1..mapped).map { "c$it" }.toMutableSet()
        var failing: Set<String> = emptySet()
        var questions = 0
        var failedRuns = 0
        /** An answer the user gives while the next sync runs, after its plan and before it holds what it asks about. */
        var answerDuring: (() -> Unit)? = null
        /** The count the prompt showed after the last sync (RemoteDeletionGuard.promptStoredQuestion), 0 when taken down. */
        var prompt = 0

        /** One sync against what Proton lists; returns how many contacts the question holds after it. */
        fun sync(server: Set<String>): Int {
            val t = RemoteDeletionGuard.TYPE_CONTACTS
            RemoteDeletionGuard.adoptLegacyApproval(p, t, "acct")
            RemoteDeletionGuard.prunePending(p, t, "acct", server)
            RemoteDeletionGuard.pruneKept(p, t, "acct", server)
            RemoteDeletionGuard.pruneConfirmed(p, t, "acct", server)
            val kept = RemoteDeletionGuard.keptIds(p, t, "acct")
            val gone = rows.filter { it !in server && it !in kept }
            val stale = RemoteDeletionGuard.pendingIds(p, t, "acct") - gone.toSet()
            if (stale.isNotEmpty()) RemoteDeletionGuard.forgetPending(p, t, "acct", stale)
            val confirmed = RemoteDeletionGuard.confirmedIds(p, t, "acct")
            val plan = RemoteDeletionGuard.planRemovals(gone, confirmed, RemoteDeletionGuard.pendingIds(p, t, "acct"), server.size, rows.size)
            answerDuring?.invoke()
            answerDuring = null
            if (plan.hold.isEmpty()) {
                RemoteDeletionGuard.clearPending(p, t, "acct")
                prompt = 0
            } else {
                val before = RemoteDeletionGuard.pendingIds(p, t, "acct")
                RemoteDeletionGuard.addPending(p, t, "acct", plan.hold)
                if (!before.containsAll(RemoteDeletionGuard.pendingIds(p, t, "acct"))) questions++
                prompt = RemoteDeletionGuard.pendingCount(p, t, "acct")
            }
            val failed = plan.remove.filterTo(HashSet()) { it in failing }
            rows.removeAll(plan.remove - failed)
            val raws = failed.map { it.drop(1).toLong() }.toSet()
            for (raw in raws) {
                if (me.proton.sync.contacts.ContactRemovalFailures.failsRun(
                        me.proton.sync.contacts.ContactRemovalFailures.recordFailure(p, "acct", raw)
                    )
                ) failedRuns++
            }
            me.proton.sync.contacts.ContactRemovalFailures.retain(p, "acct") { it in raws }
            RemoteDeletionGuard.settleConfirmed(p, t, "acct", confirmed, failed)
            return RemoteDeletionGuard.pendingIds(p, t, "acct").size
        }
    }

    @Test
    fun `removals the phone cannot carry out keep their answer and are never asked about again`() {
        val phone = ContactsPhone(mapped = 20)
        // Proton lists none of them any more: the whole address book is held, one question.
        assertEquals(20, phone.sync(emptySet()))
        assertEquals(1, phone.questions)
        RemoteDeletionGuard.approve(phone.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct")
        // The provider refuses every removal. 2.2.9 cleared the answer after this sync, and the next one held all 20
        // again (Proton empty): a new question at every sync. Now each sync tries them again without asking: the first
        // three fail their run (B-018's strike limit), the later ones only count, and the lasting notice names them.
        phone.failing = phone.rows.toSet()
        repeat(5) { assertEquals(0, phone.sync(emptySet())) }
        assertEquals(1, phone.questions)
        assertEquals(20 * 3, phone.failedRuns)
        assertEquals(20, me.proton.sync.contacts.ContactRemovalFailures.failedForGood(phone.p, "acct").size)
        assertEquals(20, RemoteDeletionGuard.confirmedIds(phone.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct").size)
        // The provider lets go of all but one: removed; the last keeps its answer until it goes too.
        phone.failing = setOf("c7")
        phone.sync(emptySet())
        assertEquals(setOf("c7"), phone.rows)
        assertEquals(setOf("c7"), RemoteDeletionGuard.confirmedIds(phone.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct"))
        assertEquals(setOf(7L), me.proton.sync.contacts.ContactRemovalFailures.failedForGood(phone.p, "acct"))
        phone.failing = emptySet()
        phone.sync(emptySet())
        assertEquals(emptySet<String>(), phone.rows)
        assertEquals(emptySet<String>(), RemoteDeletionGuard.confirmedIds(phone.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct"))
        assertEquals(emptySet<Long>(), me.proton.sync.contacts.ContactRemovalFailures.failedForGood(phone.p, "acct"))
        assertEquals(1, phone.questions)
    }

    @Test
    fun `a held contact whose row went leaves the question, and the answer covers only the others`() {
        val phone = ContactsPhone(mapped = 12)
        assertEquals(12, phone.sync(emptySet()))
        // The user deletes one of them on the phone meanwhile (the upload sends it, Proton answers already gone).
        phone.rows.remove("c1")
        assertEquals(11, phone.sync(emptySet()))
        RemoteDeletionGuard.approve(phone.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct")
        assertEquals((2..12).map { "c$it" }.toSet(), RemoteDeletionGuard.confirmedIds(phone.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct"))
        phone.sync(emptySet())
        assertEquals(emptySet<String>(), phone.rows)
        assertEquals(1, phone.questions)
    }

    @Test
    fun `an answer given while a sync runs leaves no prompt behind, and the answer stands`() {
        val phone = ContactsPhone(mapped = 12)
        assertEquals(12, phone.sync(emptySet()))
        assertEquals(12, phone.prompt)
        // "Delete from phone" tapped while the next sync runs, after it planned to hold the twelve again. The prompt shows
        // the question as stored after the hold: none waits, so it goes. Posted with the twelve the sync planned with, it
        // came back with nothing behind it, both its buttons ignored, and a "Keep on phone" tapped there changed nothing.
        phone.answerDuring = { RemoteDeletionGuard.approve(phone.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct") }
        assertEquals(0, phone.sync(emptySet()))
        assertEquals(0, phone.prompt)
        assertEquals(12, RemoteDeletionGuard.confirmedIds(phone.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct").size)
        assertEquals(1, phone.questions)
        phone.sync(emptySet())
        assertEquals(emptySet<String>(), phone.rows)
        // An answer that covers only part of what the sync holds: the prompt asks about the rest, with their count. Twelve
        // of twenty held; six more go on Proton, and the answer comes while the sync holds all eighteen.
        val more = ContactsPhone(mapped = 20)
        assertEquals(12, more.sync((13..20).map { "c$it" }.toSet()))
        more.answerDuring = { RemoteDeletionGuard.approve(more.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct") }
        assertEquals(6, more.sync((19..20).map { "c$it" }.toSet()))
        assertEquals((13..18).map { "c$it" }.toSet(), RemoteDeletionGuard.pendingIds(more.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct"))
        assertEquals(6, more.prompt)
        assertEquals((1..12).map { "c$it" }.toSet(), RemoteDeletionGuard.confirmedIds(more.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct"))
    }

    @Test
    fun `every prompt shows the question as stored, and only the guard posts it`() {
        val guard = File("src/main/java/me/proton/sync/RemoteDeletionGuard.kt").readText().replace("\r\n", "\n")
        val prompt = guard.substringAfter("fun promptStoredQuestion(c: Context, t: String, a: String): Int {").substringBefore("\n    }\n")
        assertTrue(prompt, prompt.contains("val n = pendingCount(c, t, a)"))
        assertTrue(prompt, prompt.contains(
            "if (n > 0) SyncNotificationHelper.showRemoteDeletionPrompt(c, a, t, n) else SyncNotificationHelper.cancelRemoteDeletionPrompt(c, a, t)"
        ))
        // Every other caller went through it: a pass that posted the count it planned with put a prompt back after an
        // answer given while it ran (2.2.10).
        val posters = File("src/main/java").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
            .filter { f -> f.readText().lines().any { "showRemoteDeletionPrompt(" in it && "fun showRemoteDeletionPrompt(" !in it } }
            .map { it.name }.toList()
        assertEquals(listOf("RemoteDeletionGuard.kt"), posters)
    }

    @Test
    fun `a contact back on Proton loses its answer, and a later deletion of it is asked about again`() {
        val phone = ContactsPhone(mapped = 12)
        phone.sync(emptySet())
        RemoteDeletionGuard.approve(phone.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct")
        phone.failing = phone.rows.toSet()
        phone.sync(emptySet())
        // All twelve restored on Proton: no longer to be removed, nothing confirmed any more.
        val all = phone.rows.toSet()
        phone.sync(all)
        assertEquals(emptySet<String>(), RemoteDeletionGuard.confirmedIds(phone.p, RemoteDeletionGuard.TYPE_CONTACTS, "acct"))
        // Deleted on Proton again: a new question.
        assertEquals(12, phone.sync(emptySet()))
        assertEquals(2, phone.questions)
    }

    @Test
    fun `the paths that wipe local data drop the confirmations and the removal failures with their notices`() {
        val guard = File("src/main/java/me/proton/sync/RemoteDeletionGuard.kt").readText().replace("\r\n", "\n")
        val forget = guard.substringAfter("fun forgetHolds(c: Context, t: String, a: String) {").substringBefore("\n    }\n")
        assertTrue(forget, forget.contains("prefs(c).edit().remove(confirmedKey(t, a)).apply()"))
        assertTrue(forget, forget.contains("forgetRemovalFailures(c, t, a)"))
        // The calendar's collision prompts and "Keep mine" answers, whose rows these paths remove (2.2.10, with review
        // finding R9CAL-REV-6): with calendar sync switched off no sync would take a prompt down, and its answer asked for one.
        val calendarBlock = forget.substringAfter("if (t == TYPE_CALENDAR) {").substringBefore("\n        }\n")
        assertTrue(calendarBlock, calendarBlock.contains(
            "for (event in me.proton.sync.calendar.EventConflictGuard.forgetAll(c, a)) SyncNotificationHelper.cancelEventConflict(c, a, event)"
        ))
        val conflicts = File("src/main/java/me/proton/sync/calendar/EventConflictGuard.kt").readText().replace("\r\n", "\n")
        val all = conflicts.substringAfter("fun forgetAll(").substringBefore("\n    }\n")
        assertTrue(all, all.contains("prefs(c).edit().remove(heldKey(accountName)).remove(localWinsKey(accountName)).remove(restoreKey(accountName)).remove(comingBackKey(accountName)).apply()"))
        val failures = guard.substringAfter("private fun forgetRemovalFailures(").substringBefore("\n    }\n")
        for (line in listOf(
            "me.proton.sync.calendar.EventRemovalFailures.forgetAll(p, a)",
            "SyncNotificationHelper.cancelEventRemovalsFailed(c, a)",
            "me.proton.sync.contacts.ContactRemovalFailures.forgetAll(p, a)",
            "SyncNotificationHelper.cancelContactRemovalsFailed(c, a)",
            "TYPE_CONTACTS_FILTER -> me.proton.sync.contacts.filter.FilterRemovalFailures.forgetAll(p, a)",
            // And the uploads Proton did not take, with their notices (review finding R2-CNP-4 of the round-2 merge): with
            // sync switched off no upload settled them, and the notices named rows no longer on the phone.
            "me.proton.sync.contacts.ContactEditRefusals.forgetAll(p, a)",
            "SyncNotificationHelper.cancelContactEditsRefused(c, a)",
            "me.proton.sync.contacts.ContactDeletionFailures.forgetAll(p, a)",
            "SyncNotificationHelper.cancelContactDeletionsRefused(c, a)",
            "me.proton.sync.calendar.EventDeletionFailures.forgetAll(p, a)",
            "SyncNotificationHelper.cancelEventDeletionsRefused(c, a)",
            "val uploads = me.proton.sync.calendar.EventUploadRefusals.strikesOf(p, a).keys",
            "me.proton.sync.calendar.EventUploadRefusals.keepOnPhone(p, a, eventRowsOnPhone(c, uploads))",
            "SyncNotificationHelper.cancelEventUploadsRefused(c, a)",
            // And the notices of what Proton has that the phone could not bring down (review finding RV-DOWNLOAD-NOTICE of
            // the round-2 merge): the calendar's keeps its counts, which name Proton's events, so the next calendar sync
            // posts it again only while it is still true; the contacts too large for the phone are tried once more.
            "me.proton.sync.calendar.EventDownloadFailures.forgetNoticed(p, a)",
            "SyncNotificationHelper.cancelEventDownloadsFailed(c, a)",
            "me.proton.sync.contacts.ContactDownloadHolds.clear(p, a)",
            "SyncNotificationHelper.cancelContactsTooLarge(c, a)",
            "me.proton.sync.contacts.ContactReadFailures.forgetNoticed(p, a)",
            "SyncNotificationHelper.cancelContactsUnread(c, a)",
        )) assertTrue(line, failures.contains(line))
        // Each type's own: the calendar's under TYPE_CALENDAR, the contacts' under TYPE_CONTACTS.
        val calendar = failures.substringAfter("TYPE_CALENDAR -> {").substringBefore("TYPE_CONTACTS -> {")
        assertTrue(calendar, calendar.contains("EventUploadRefusals.keepOnPhone(") && !calendar.contains("ContactEditRefusals"))
        assertTrue(calendar, calendar.contains("EventDownloadFailures.forgetNoticed(") && !calendar.contains("ContactDownloadHolds"))
        assertFalse("the download counts stay", failures.contains("EventDownloadFailures.retainCalendars(") || failures.contains("EventDownloadFailures.store("))
        val contacts = failures.substringAfter("TYPE_CONTACTS -> {").substringBefore("TYPE_CONTACTS_FILTER ->")
        assertTrue(contacts, contacts.contains("ContactEditRefusals.forgetAll(") && !contacts.contains("EventUploadRefusals"))
        assertTrue(contacts, contacts.contains("ContactDownloadHolds.clear(") && !contacts.contains("EventDownloadFailures"))
        // The rows still on the phone are read by id, no read for none, and a failed read lets every count go.
        val onPhone = guard.substringAfter("private fun eventRowsOnPhone(").substringBefore("\n    }\n")
        assertTrue(onPhone, onPhone.contains("if (ids.isEmpty()) return emptySet()"))
        assertTrue(onPhone, onPhone.contains(") ?: return null"))
        assertTrue(onPhone, onPhone.contains("} catch (e: Exception) {"))
        // The backup restore drops them after its rows are gone, so only the spared rows keep their counts.
        val import = File("src/main/java/me/proton/sync/backup/ImportManager.kt").readText().replace("\r\n", "\n")
        val wipe = import.substringAfter("private suspend fun wipeLocalAccountData(").substringBefore("private fun writeSettings(")
        val partial = wipe.indexOf("SyncLog.w(TAG, \"Provider wipe for '\$displayName' partially failed: \${e.message}\")")
        assertTrue(wipe, partial >= 0 && wipe.indexOf("me.proton.sync.RemoteDeletionGuard.forgetAllHolds(context, displayName)") > partial)
        assertEquals(wipe, 1, Regex(Regex.escape("forgetAllHolds(")).findAll(wipe).count())
        // The answers stay out of the question's state keys: the screens show what waits, not what was answered.
        assertFalse(RemoteDeletionGuard.isStateKey(confirmedKey(), t, acct))
    }
}
