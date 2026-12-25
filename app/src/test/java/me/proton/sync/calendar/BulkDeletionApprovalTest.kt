package me.proton.sync.calendar

import me.proton.sync.SyncPreferences
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-020 (2.2.10): the user's "Delete on Proton" for a bulk deletion made on the phone is kept for the same deletions
 * until each is settled. Until 2.2.9 the answer was one flag that the end of the next deletion pass cleared whatever
 * Proton answered, so a deletion Proton refused, or one that could not be sent, was found missing by the next sync and
 * asked about again while it still looked like a bulk one: up to three times for a refusal (the third gives it up,
 * DeletionPassRefusals), and at every sync while the network failed. Now "Delete on Proton" confirms exactly the ids the
 * question showed (BulkDeletionGuard.confirmHeld), a confirmed deletion is sent without asking until Proton takes it or
 * the pass gives it up, and anything else is judged on its own.
 *
 * [Phone] runs the deletion pass over syncs as CalendarSyncAdapter.reconcileDeletedEvents does (the wiring tests at the
 * end hold the code to it): BulkDeletionGuard.startPass, a plan per calendar, the deletions sent and settled with
 * DeletionPassRefusals' strikes, then finishPass with the confirmed ids still mapped; before it, at a sync's start, the
 * restore that "Keep on Proton" asked for (applyBulkDeletionRestore), which keeps the confirmed deletions of its
 * calendars (BulkDeletionGuard.keptByRestore). Made-up accounts and ids only.
 */
class BulkDeletionApprovalTest {

    private val account = "bulk-approval-a@example.test"

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val CAL = "calProtonAAAA"
        const val OTHER_CAL = "calProtonBBBB"
    }

    /**
     * One account's calendars on the phone and on Proton, over syncs. [mapped]: event id to its calendar, for every
     * mapping; [gone]: mapped events whose row is no longer on the phone; [comingBack]: given up this sync, mapped again
     * (row and all) by the next sync's download; [rows]: each mapped event's phone row id, a new one whenever a
     * download writes the event again; [restored]: the events Keep on Proton's restore downloaded again, in order.
     */
    private class Phone(val prefs: FakePrefs, val accountName: String) {
        val mapped = LinkedHashMap<String, String>()
        val gone = LinkedHashSet<String>()
        val comingBack = LinkedHashSet<String>()
        val rows = HashMap<String, Long>()
        private var nextRow = 1L
        val restored = mutableListOf<String>()
        /** Calendars whose rows the pass cannot read at a sync. */
        val unreadable = HashSet<String>()
        /** Each question raised: the count the prompt showed. */
        val asked = mutableListOf<Int>()
        val sent = mutableListOf<String>()
        var promptShown = false

        fun add(calendar: String, vararg ids: String) = ids.forEach {
            mapped[it] = calendar
            rows[it] = nextRow++
        }

        /** What the next sync's download brings, event id to calendar: on the phone before that sync's deletion pass. */
        val arriving = LinkedHashMap<String, String>()

        /** One sync's deletion pass; [answer] is Proton's: 200 taken, a status refused, null a request that threw. */
        fun sync(answer: (String) -> Int?) {
            for (id in comingBack) {
                mapped[id] = mapped[id] ?: CAL
                rows[id] = nextRow++
            }
            comingBack.clear()
            val wiped = restore()
            // sweepStaleRetryCounters (pruneDeletionPassRefusals), after the restore and before the download: the
            // counts of events without a mapping go.
            DeletionPassRefusals.retain(prefs, accountName) { it in mapped }
            val before = mapped.keys.toHashSet()
            for ((id, calendar) in arriving) add(calendar, id)
            arriving.clear()
            // The download maps the restored events again, each with a new row.
            for ((id, calendar) in wiped) {
                mapped[id] = calendar
                rows[id] = nextRow++
            }
            val pass = BulkDeletionGuard.startPass(prefs, accountName)
            for (calendar in mapped.values.toSet()) {
                val calendarIds = mapped.filterValues { it == calendar }.keys.toList()
                if (calendar in unreadable) {
                    pass.notRead(calendar, calendarIds)
                    continue
                }
                val missing = calendarIds.filter { it in gone }
                if (missing.isEmpty()) continue
                val there = mapped.keys.filter { it !in gone }.mapTo(HashSet()) { rows.getValue(it) }
                val (present, total) = BulkDeletionGuard.shareOf(calendarIds.associateWith { rows[it] }, missing.toSet(), before, there)
                val plan = pass.plan(calendar, missing, present, total)
                for (id in plan.send) {
                    sent += id
                    when (val code = answer(id)) {
                        null -> Unit
                        200 -> {
                            mapped.remove(id)
                            gone.remove(id)
                            DeletionPassRefusals.forget(prefs, accountName, id)
                        }
                        else -> {
                            val refusals = DeletionPassRefusals.recordRefusal(prefs, accountName, id)
                            if (DeletionPassRefusals.givesUp(code, refusals)) {
                                // giveUpPassDeletion: the mapping goes; the next download brings the event back.
                                mapped.remove(id)
                                gone.remove(id)
                                comingBack.add(id)
                                DeletionPassRefusals.forget(prefs, accountName, id)
                            }
                        }
                    }
                }
            }
            // settleBulkDeletionQuestion: the candidates still mapped (with a row id) stay confirmed.
            val stillMapped = pass.confirmedCandidates().filterTo(HashSet()) { it in mapped }
            val held = BulkDeletionGuard.finishPass(prefs, accountName, pass, stillMapped)
            if (held > 0) asked += held
            promptShown = held > 0
        }

        /**
         * Keep on Proton's restore at the start of a sync, as CalendarSyncAdapter.applyBulkDeletionRestore does it: the
         * rows and mappings of the question's calendars go, but those of the confirmed deletions the restore keeps
         * (BulkDeletionGuard.keptByRestore), whose rows stay gone. Returns the wiped ones, event id to calendar, which
         * the download maps again (every event still on Proton).
         */
        /** Cut short: the restore ends by an exception after this many of its steps (a row deleted, an event's mapping forgotten). */
        var cutAfter = Int.MAX_VALUE

        private fun restore(): Map<String, String> {
            var steps = 0
            fun step() { if (++steps > cutAfter) throw IllegalStateException("cut short") }
            val calendars = BulkDeletionGuard.restoreCalendars(prefs, accountName) ?: return emptyMap()
            val confirmed = BulkDeletionGuard.confirmedIds(prefs, accountName)
            val wiped = LinkedHashMap<String, String>()
            for (calendar in calendars) {
                val ids = mapped.filterValues { it == calendar }.keys.toList()
                val live = ids.filter { it !in gone }.mapTo(HashSet()) { rows.getValue(it) }
                val kept = BulkDeletionGuard.keptByRestore(ids.associateWith { rows[it] }, confirmed) { asked ->
                    asked.filterTo(HashSet()) { it in live }
                }
                BulkDeletionGuard.endConfirmations(prefs, accountName, ids.filterTo(HashSet()) { it in confirmed && it !in kept })
                for (id in ids) if (id !in kept && gone.add(id)) step() // the rows first, then the mappings
                for (id in ids) {
                    if (id in kept) continue
                    step()
                    mapped.remove(id)
                    gone.remove(id)
                    wiped[id] = calendar
                    restored += id
                }
            }
            BulkDeletionGuard.restoreDone(prefs, accountName)
            return wiped
        }

        fun confirmed() = BulkDeletionGuard.confirmedIds(prefs, accountName)
        fun held() = BulkDeletionGuard.heldIds(prefs, accountName)
    }

    // ---- The item ---------------------------------------------------------------------------------------------------

    @Test
    fun `in 2_2_9 a refused deletion of an approved bulk deletion was asked about again, up to three times`() {
        // The 2.2.9 rule, as the pass had it: one approval flag, read at the start of the pass and cleared at its end
        // when nothing was held, whatever Proton answered. A calendar of three events wiped on the phone; Proton refuses
        // one of the deletions for good.
        var approved = false
        val mapped = linkedSetOf("A", "B", "C")
        val gone = linkedSetOf("A", "B", "C")
        val prefs = FakePrefs()
        var asked = 0
        repeat(8) {
            val approvedHere = approved
            var held = 0
            if (!approvedHere && BulkDeletionGuard.isSuspicious(gone.size, mapped.size - gone.size, mapped.size)) {
                held = gone.size
                asked++
                approved = true // the user answers Delete on Proton at once, every time
            } else {
                for (id in gone.toList()) {
                    if (id != "C") {
                        mapped.remove(id)
                        gone.remove(id)
                    } else if (DeletionPassRefusals.givesUp(422, DeletionPassRefusals.recordRefusal(prefs, account, id))) {
                        gone.remove(id)
                    }
                }
            }
            if (held == 0 && approvedHere) approved = false
        }
        // Asked once for the three, then twice more for C alone, before its third refusal gave it up.
        assertEquals(3, asked)
    }

    @Test
    fun `a confirmed deletion Proton refuses is sent again without asking until its third refusal gives it up`() {
        val phone = Phone(FakePrefs(), account)
        phone.add(CAL, "A", "B", "C")
        phone.gone.addAll(listOf("A", "B", "C"))
        // The whole calendar vanished from the phone: held, and asked about once.
        phone.sync { error("nothing is sent before the answer") }
        assertEquals(listOf(3), phone.asked)
        assertEquals(setOf("A", "B", "C"), phone.held())
        assertEquals(3, BulkDeletionGuard.confirmHeld(phone.prefs, account))
        assertEquals(setOf("A", "B", "C"), phone.confirmed())
        assertTrue(phone.held().isEmpty())
        // Proton takes A and B and refuses C, three syncs running.
        phone.sync { id -> if (id == "C") 422 else 200 }
        assertEquals(setOf("C"), phone.confirmed())
        assertFalse(phone.promptShown)
        // What the debug verbs show for it: one refusal, no rejection.
        assertEquals(1 to 0, DeletionPassRefusals.countsOf(phone.prefs, account, "C"))
        repeat(2) { phone.sync { id -> if (id == "C") 422 else 200 } }
        assertEquals(listOf("A", "B", "C", "C", "C"), phone.sent)
        assertEquals(0 to 0, DeletionPassRefusals.countsOf(phone.prefs, account, "C"))
        // Never asked again, and nothing left confirmed once C was given up: it comes back with the next sync.
        assertEquals(listOf(3), phone.asked)
        assertTrue(phone.confirmed().isEmpty())
        assertEquals(setOf("C"), phone.comingBack)
        phone.sync { error("nothing is sent: C is back on the phone") }
        assertEquals(setOf("C"), phone.mapped.keys)
        assertEquals(listOf(3), phone.asked)
        assertFalse(phone.promptShown)
        // Nothing of the question is left in the preferences.
        assertTrue(phone.prefs.values.keys.toString(), phone.prefs.values.keys.none { it.startsWith("bulk_del_") })
        // And C, back under the same Proton id, is asked about again if it vanishes with its calendar: no confirmation
        // outlived its give-up.
        phone.gone.add("C")
        phone.sync { error("held, not sent") }
        assertEquals(listOf(3, 1), phone.asked)
    }

    @Test
    fun `a confirmed deletion that cannot be sent is sent at every sync without asking until Proton takes it`() {
        val phone = Phone(FakePrefs(), account)
        phone.add(CAL, *(1..12).map { "e$it" }.toTypedArray())
        phone.add(CAL, "kept1", "kept2")
        phone.gone.addAll((1..12).map { "e$it" })
        phone.sync { error("held") }
        assertEquals(listOf(12), phone.asked)
        BulkDeletionGuard.confirmHeld(phone.prefs, account)
        // Five syncs without a network (each request threw), then one that reaches Proton.
        repeat(5) { phone.sync { null } }
        assertEquals(listOf(12), phone.asked)
        assertEquals(12, phone.confirmed().size)
        assertFalse(phone.promptShown)
        phone.sync { 200 }
        assertEquals(setOf("kept1", "kept2"), phone.mapped.keys)
        assertTrue(phone.confirmed().isEmpty())
        assertEquals(6 * 12, phone.sent.size)
        assertEquals(listOf(12), phone.asked)
    }

    @Test
    fun `the answer reaches only the deletions the question showed, never one that vanished after it`() {
        val phone = Phone(FakePrefs(), account)
        val first = (1..12).map { "a$it" }
        val later = (1..8).map { "b$it" }
        phone.add(CAL, *(first + later).toTypedArray())
        phone.gone.addAll(first)
        phone.sync { error("held") }
        assertEquals(listOf(12), phone.asked)
        // Before the answer, the provider loses the calendar's other rows too: the prompt says 20 now.
        phone.gone.addAll(later)
        phone.sync { error("held") }
        assertEquals(listOf(12, 20), phone.asked)
        // The user answers the question shown (all 20): they are confirmed.
        assertEquals(20, BulkDeletionGuard.confirmHeld(phone.prefs, account))
        // Another glitch: two events of another calendar vanish after the answer. They are asked about on their own, the
        // twenty go.
        phone.add(OTHER_CAL, "x1", "x2")
        phone.gone.addAll(listOf("x1", "x2"))
        phone.sync { 200 }
        assertEquals((first + later).toSet(), phone.sent.toSet())
        assertEquals(listOf(12, 20, 2), phone.asked)
        assertEquals(setOf("x1", "x2"), phone.held())
        // In 2.2.9 the one flag approved the next pass's deletions in every calendar, x1 and x2 included.
    }

    @Test
    fun `an unanswered question stays when the calendar grows, whatever share of it the question is by then`() {
        // 12 of 20 vanish, five new events come before the answer: 12 of 25 is under half. And a calendar of three wiped, with one new event.
        for ((synced, vanished, new) in listOf(Triple(20, 12, 5), Triple(3, 3, 1))) {
            val phone = Phone(FakePrefs(), account)
            phone.add(CAL, *(1..synced).map { "e$it" }.toTypedArray())
            val lost = (1..vanished).map { "e$it" }
            phone.gone.addAll(lost)
            phone.sync { error("held") }
            phone.add(CAL, *(1..new).map { "n$it" }.toTypedArray())
            repeat(3) { phone.sync { 200 } }
            assertEquals("nothing goes to Proton unasked", emptyList<String>(), phone.sent)
            assertEquals(lost.toSet(), phone.held())
            assertEquals(List(4) { vanished }, phone.asked)
            // Answered, exactly those go.
            BulkDeletionGuard.confirmHeld(phone.prefs, account)
            phone.sync { 200 }
            assertEquals(lost, phone.sent)
            assertFalse(phone.promptShown)
        }
    }

    @Test
    fun `what comes down in the same sync does not dilute what vanished before it`() {
        for ((synced, vanished, new) in listOf(Triple(9, 9, 1), Triple(20, 12, 5))) {
            val phone = Phone(FakePrefs(), account)
            phone.add(CAL, *(1..synced).map { "e$it" }.toTypedArray())
            phone.gone.addAll((1..vanished).map { "e$it" })
            (1..new).forEach { phone.arriving["n$it"] = CAL }
            phone.sync { 200 }
            assertEquals("$vanished of $synced", emptyList<String>(), phone.sent)
            assertEquals("$vanished of $synced", listOf(vanished), phone.asked)
        }
        // Small deletions go as ever, also of an event that came down in this very sync.
        val phone = Phone(FakePrefs(), account)
        phone.add(CAL, *(1..20).map { "e$it" }.toTypedArray())
        phone.gone.addAll(listOf("e1", "e2"))
        phone.arriving["n1"] = CAL
        phone.arriving["x1"] = OTHER_CAL
        phone.arriving["x2"] = OTHER_CAL
        phone.gone.add("x1")
        phone.sync { 200 }
        assertEquals(setOf("e1", "e2", "x1"), phone.sent.toSet())
        assertEquals(emptyList<Int>(), phone.asked)
        // A provider that starts again gives a new event the row id an old one had: that one is not there for it.
        val rows = mapOf<String, Long?>("e1" to 1L, "e2" to 2L, "n1" to 1L)
        assertEquals(0 to 2, BulkDeletionGuard.shareOf(rows, setOf("e2"), setOf("e1", "e2"), setOf(1L)))
    }

    @Test
    fun `while a question waits, what else vanishes joins it or is judged on its own, and rows that are back leave it`() {
        val phone = Phone(FakePrefs(), account)
        phone.add(CAL, *(1..20).map { "e$it" }.toTypedArray())
        phone.gone.addAll((1..12).map { "e$it" })
        phone.sync { error("held") }
        // Three more of a calendar that has not grown: they look like the same loss, and join.
        phone.gone.addAll(listOf("e13", "e14", "e15"))
        phone.sync { error("held") }
        assertEquals(15, phone.held().size)
        // Grown to 45, one event the user deletes is one deletion: it goes, the question stays as it was.
        phone.add(CAL, *(1..25).map { "n$it" }.toTypedArray())
        phone.gone.add("n1")
        phone.sync { 200 }
        assertEquals(listOf("n1"), phone.sent)
        assertEquals(15, phone.held().size)
        // Rows back on the phone leave it, down to one, which is still asked about.
        phone.gone.removeAll((2..15).map { "e$it" }.toSet())
        phone.sync { 200 }
        assertEquals(setOf("e1"), phone.held())
        // Proton no longer has it: nothing is left to ask, or to send.
        phone.mapped.remove("e1")
        phone.gone.remove("e1")
        phone.sync { 200 }
        assertFalse(phone.promptShown)
        assertEquals(listOf("n1"), phone.sent)
        assertEquals(listOf(12, 15, 15, 1), phone.asked)
        // The calendar shrinking: the last events left vanish as well, and all of it is asked about.
        val small = Phone(FakePrefs(), account)
        small.add(CAL, *(1..12).map { "e$it" }.toTypedArray())
        small.gone.addAll((1..10).map { "e$it" })
        small.sync { error("held") }
        small.mapped.remove("e12")
        small.gone.add("e11")
        small.sync { error("held") }
        assertEquals(listOf(10, 11), small.asked)
    }

    @Test
    fun `a question open at the update stays, with its ids or, asked by 2_2_9 without, for what is missing in its calendars`() {
        for (ids in listOf(true, false)) {
            val phone = Phone(FakePrefs(), account)
            phone.add(CAL, *(1..25).map { "e$it" }.toTypedArray())
            phone.add(OTHER_CAL, "x1", "x2", "x3")
            val lost = (1..12).map { "e$it" }
            phone.gone.addAll(lost)
            phone.gone.add("x1")
            // As the older version left it, the calendar grown since.
            phone.prefs.edit().apply {
                if (ids) putStringSet("bulk_del_held_$account", lost.toSet())
                putInt("bulk_del_pending_count_$account", 12)
                putStringSet("bulk_del_pending_cals_$account", setOf(CAL))
            }.apply()
            phone.sync { 200 }
            assertEquals("ids $ids: another calendar's single deletion goes", listOf("x1"), phone.sent)
            assertEquals("ids $ids", lost.toSet(), phone.held())
            assertEquals("ids $ids", listOf(12), phone.asked)
        }
    }

    @Test
    fun `a restore cut short anywhere is done again before the next deletion pass, and nothing of it is deleted on Proton`() {
        var cut = 0
        while (true) {
            val phone = Phone(FakePrefs(), account)
            phone.add(CAL, *(1..12).map { "e$it" }.toTypedArray())
            phone.add(OTHER_CAL, *(1..3).map { "x$it" }.toTypedArray())
            // One deletion confirmed earlier whose row is back, one still to be sent.
            phone.prefs.edit().putStringSet("bulk_del_confirmed_$account", setOf("e12", "e11")).apply()
            phone.gone.addAll((1..11).map { "e$it" } + listOf("x1", "x2", "x3"))
            phone.sync { null } // no network: e11 is tried and stays confirmed
            phone.sent.clear()
            phone.prefs.edit().putStringSet("bulk_del_confirmed_$account", setOf("e12", "e11")).apply()
            BulkDeletionGuard.requestRestore(phone.prefs, account)
            phone.cutAfter = cut
            val wasCut = runCatching { phone.sync { 200 } }.isFailure
            assertEquals("cut after $cut", emptyList<String>(), if (wasCut) phone.sent else emptyList())
            assertEquals("cut after $cut", wasCut, (BulkDeletionGuard.restoreCalendars(phone.prefs, account) != null))
            phone.cutAfter = Int.MAX_VALUE
            phone.sync { 200 }
            assertEquals("cut after $cut: only the deletion confirmed and still pending", listOf("e11"), phone.sent)
            assertEquals("cut after $cut", emptySet<String>(), phone.held())
            assertFalse("cut after $cut", (BulkDeletionGuard.restoreCalendars(phone.prefs, account) != null))
            if (!wasCut) break
            cut++
        }
        assertTrue("every step was cut: $cut", cut > 12)
    }

    @Test
    fun `a confirmation answered while a pass runs is neither dropped nor asked about again`() {
        val phone = Phone(FakePrefs(), account)
        phone.add(CAL, "A", "B", "C")
        phone.gone.addAll(listOf("A", "B", "C"))
        phone.sync { error("held") }
        // A pass starts (it reads no confirmation yet and holds the three again); the user answers meanwhile.
        val pass = BulkDeletionGuard.startPass(phone.prefs, account)
        val plan = pass.plan(CAL, listOf("A", "B", "C"), 0, 3)
        assertEquals(setOf("A", "B", "C"), plan.hold)
        assertEquals(3, BulkDeletionGuard.confirmHeld(phone.prefs, account))
        val held = BulkDeletionGuard.finishPass(phone.prefs, account, pass, emptySet())
        // The prompt goes, the three stay confirmed, and the next sync sends them.
        assertEquals(0, held)
        assertEquals(setOf("A", "B", "C"), phone.confirmed())
        assertTrue(phone.held().isEmpty())
        phone.sync { 200 }
        assertTrue(phone.mapped.isEmpty())
        assertEquals(listOf(3), phone.asked)
    }

    @Test
    fun `rows back on the phone end the question and the confirmations, and an unread calendar keeps both`() {
        val phone = Phone(FakePrefs(), account)
        phone.add(CAL, "A", "B", "C")
        phone.add(OTHER_CAL, "D", "E")
        phone.gone.addAll(listOf("A", "B", "C", "D", "E"))
        phone.sync { error("held") }
        assertEquals(listOf(5), phone.asked)
        // The question's calendars, as stored: what Keep on Proton downloads again.
        assertEquals(setOf(CAL, OTHER_CAL), phone.prefs.getStringSet("bulk_del_pending_cals_$account", null))
        BulkDeletionGuard.confirmHeld(phone.prefs, account)
        // A calendar the pass cannot read keeps what was confirmed for it; the other's rows came back (the glitch
        // healed before the sync): nothing is sent for it and its confirmations end.
        phone.unreadable.add(OTHER_CAL)
        phone.gone.removeAll(listOf("A", "B", "C"))
        phone.sync { error("nothing is sent") }
        assertTrue(phone.sent.isEmpty())
        assertEquals(setOf("D", "E"), phone.confirmed())
        // Readable again: D and E go without asking.
        phone.unreadable.clear()
        phone.sync { 200 }
        assertEquals(listOf("D", "E"), phone.sent)
        assertTrue(phone.confirmed().isEmpty())
        // A held question of an unread calendar stays up as it was.
        val q = Phone(FakePrefs(), account)
        q.add(CAL, "A", "B")
        q.gone.addAll(listOf("A", "B"))
        q.sync { error("held") }
        q.unreadable.add(CAL)
        q.sync { error("nothing is read") }
        assertEquals(setOf("A", "B"), q.held())
        assertTrue(q.promptShown)
        // Its rows back, the question goes and the prompt with it.
        q.unreadable.clear()
        q.gone.clear()
        q.sync { error("nothing is sent") }
        assertTrue(q.held().isEmpty())
        assertFalse(q.promptShown)
        assertNull(q.prefs.getStringSet("bulk_del_pending_cals_$account", null))
    }

    @Test
    fun `an answer to a question 2_2_9 asked approves its calendars once, and their refused deletions stay confirmed`() {
        // 2.2.9 stored the count and the calendars, no ids; its answer was the flag alone.
        val prefs = FakePrefs()
        prefs.edit().putInt("bulk_del_pending_count_$account", 3)
            .putStringSet("bulk_del_pending_cals_$account", setOf(CAL)).apply()
        // Answered with 2.2.10's receiver: the flag, as nothing names the ids.
        assertEquals(3, BulkDeletionGuard.confirmHeld(prefs, account))
        assertEquals(setOf(CAL), BulkDeletionGuard.legacyApproval(prefs, account))
        assertTrue(BulkDeletionGuard.confirmedIds(prefs, account).isEmpty())
        val phone = Phone(prefs, account)
        phone.add(CAL, "A", "B", "C")
        phone.add(OTHER_CAL, "D")
        phone.gone.addAll(listOf("A", "B", "C", "D"))
        phone.sync { id -> if (id == "C") 422 else 200 }
        // The approved calendar's three went; D, in a calendar the question did not name, is held and asked about.
        assertEquals(listOf("A", "B", "C"), phone.sent)
        assertEquals(listOf(1), phone.asked)
        assertEquals(setOf("D"), phone.held())
        // The flag is spent, and C, refused, is a confirmed deletion now.
        assertNull(BulkDeletionGuard.legacyApproval(prefs, account))
        assertEquals(setOf("C"), phone.confirmed())
        phone.sync { id -> if (id == "C") 422 else error("D waits for its answer") }
        assertEquals(listOf("A", "B", "C", "C"), phone.sent)
        // A flag that names no calendar approves nothing; with nothing waiting an answer confirms nothing.
        val bare = FakePrefs()
        bare.edit().putBoolean("bulk_del_approved_$account", true).apply()
        assertNull(BulkDeletionGuard.legacyApproval(bare, account))
        assertEquals(0, BulkDeletionGuard.confirmHeld(FakePrefs(), account))
    }

    @Test
    fun `the paths that wipe the mappings drop the question and the confirmations, and a removed account's keys go`() {
        val prefs = FakePrefs()
        val phone = Phone(prefs, account)
        phone.add(CAL, "A", "B")
        phone.gone.addAll(listOf("A", "B"))
        phone.sync { error("held") }
        BulkDeletionGuard.confirmHeld(prefs, account)
        phone.add(CAL, "C", "D")
        phone.gone.addAll(listOf("C", "D"))
        phone.sync { id -> if (id == "A") 200 else null }
        assertEquals(setOf("B"), BulkDeletionGuard.confirmedIds(prefs, account))
        assertEquals(setOf("C", "D"), BulkDeletionGuard.heldIds(prefs, account))
        prefs.edit().putBoolean("bulk_del_approved_$account", true).putBoolean("bulk_del_restore_$account", true).apply()
        // Every key the guard writes for an account is one of its prefixes, each listed for account removal and rename.
        val written = prefs.values.keys.filter { it.startsWith("bulk_del_") }
        assertEquals(6, written.size)
        for (key in written) {
            val prefix = BulkDeletionGuard.ACCOUNT_KEY_PREFIXES.single { key == it + account }
            assertTrue(prefix, prefix in SyncPreferences.ACCOUNT_SCOPED_PREFIXES)
            assertEquals(key, listOf(account), SyncPreferences.accountNamesOfKey(key))
        }
        assertEquals(written.toSet(), SyncPreferences.keysOfRemovedAccounts(written, setOf("other@example.test")).keys)
        assertTrue(SyncPreferences.keysOfRemovedAccounts(written, setOf(account)).isEmpty())
        // RemoteDeletionGuard.forgetHolds for the calendar (sync switched off, Remote to Local, an import, a removal).
        BulkDeletionGuard.forget(prefs, account)
        assertTrue(prefs.values.keys.none { it.startsWith("bulk_del_") })
        // Keep on Proton's restore, at the next sync's start, takes the question's ids with the rest of it; the
        // confirmations of an earlier answer stay, and the restore keeps their mappings (the tests below).
        val keep = Phone(FakePrefs(), account)
        keep.add(CAL, "A", "B")
        keep.gone.add("A")
        keep.gone.add("B")
        keep.sync { error("held") }
        assertEquals(setOf("A", "B"), keep.held())
        assertNull(BulkDeletionGuard.restoreCalendars(keep.prefs, account))
        keep.prefs.edit().putBoolean("bulk_del_restore_$account", true)
            .putStringSet("bulk_del_confirmed_$account", setOf("Z")).apply()
        assertEquals(setOf(CAL), BulkDeletionGuard.restoreCalendars(keep.prefs, account))
        assertEquals("until every calendar is done", setOf("A", "B"), keep.held())
        BulkDeletionGuard.restoreDone(keep.prefs, account)
        assertTrue(keep.held().isEmpty())
        assertEquals(setOf("bulk_del_confirmed_$account"), keep.prefs.values.keys.filter { it.startsWith("bulk_del_") }.toSet())
    }

    // ---- Keep on Proton for a later question ------------------------------------------------------------------------

    @Test
    fun `Keep on Proton for a later question leaves the earlier confirmed deletions of its calendar confirmed`() {
        val phone = Phone(FakePrefs(), account)
        val first = (1..12).map { "e$it" }
        phone.add(CAL, *first.toTypedArray())
        phone.add(CAL, "D", "E")
        phone.gone.addAll(first)
        // Twelve of fourteen vanished: held, asked about, and confirmed with Delete on Proton.
        phone.sync { error("held") }
        assertEquals(listOf(12), phone.asked)
        BulkDeletionGuard.confirmHeld(phone.prefs, account)
        // Proton takes eleven and refuses e1.
        phone.sync { id -> if (id == "e1") 422 else 200 }
        assertEquals(setOf("e1"), phone.confirmed())
        // The provider loses the calendar's other rows: e1 goes again (the request throws: no network), and D and E,
        // the whole calendar as the user kept it, are held and asked about. The prompt counts them alone, not e1.
        phone.gone.addAll(listOf("D", "E"))
        phone.sync { id -> if (id == "e1") null else error("D and E are held") }
        assertEquals(listOf(12, 2), phone.asked)
        assertEquals(setOf("D", "E"), phone.held())
        assertEquals(setOf("e1"), phone.confirmed())
        // Keep on Proton. The next sync downloads the calendar again: D and E come back, while e1 keeps its mapping,
        // stays off the phone and is sent as confirmed, and Proton takes it. Until this, the restore wiped e1's mapping
        // too: e1 came back as a new row, and the pass dropped its confirmation without a word.
        BulkDeletionGuard.requestRestore(phone.prefs, account)
        phone.sync { id -> if (id == "e1") 200 else error("only e1 is sent") }
        assertEquals(listOf("D", "E"), phone.restored)
        assertEquals(setOf("D", "E"), phone.mapped.keys)
        assertTrue(phone.gone.isEmpty())
        assertTrue(phone.confirmed().isEmpty())
        assertEquals(listOf(12, 2), phone.asked)
        assertFalse(phone.promptShown)
        assertTrue(phone.prefs.values.keys.toString(), phone.prefs.values.keys.none { it.startsWith("bulk_del_") })
    }

    @Test
    fun `a confirmed deletion Proton keeps refusing is given up at its third refusal, its strikes kept by the restore`() {
        val phone = Phone(FakePrefs(), account)
        phone.add(CAL, "A", "B", "C")
        phone.gone.addAll(listOf("A", "B", "C"))
        phone.sync { error("held") }
        BulkDeletionGuard.confirmHeld(phone.prefs, account)
        phone.sync { id -> if (id == "A") 422 else 200 }
        assertEquals(1 to 0, DeletionPassRefusals.countsOf(phone.prefs, account, "A"))
        // Two events downloaded since, then lost by the provider: A's second refusal, and D and E asked about.
        phone.add(CAL, "D", "E")
        phone.gone.addAll(listOf("D", "E"))
        phone.sync { id -> if (id == "A") 422 else error("D and E are held") }
        assertEquals(listOf(3, 2), phone.asked)
        assertEquals(2 to 0, DeletionPassRefusals.countsOf(phone.prefs, account, "A"))
        // Keep on Proton: the restore keeps A, and its two strikes with it. The pass sends it a third time, Proton
        // refuses, and it is given up: it comes back with the next sync, and the rejected-events notice names it.
        BulkDeletionGuard.requestRestore(phone.prefs, account)
        phone.sync { id -> if (id == "A") 422 else error("only A is sent") }
        assertEquals(listOf("D", "E"), phone.restored)
        assertEquals(listOf("A", "B", "C", "A", "A"), phone.sent)
        assertEquals(setOf("A"), phone.comingBack)
        assertEquals(0 to 0, DeletionPassRefusals.countsOf(phone.prefs, account, "A"))
        assertTrue(phone.confirmed().isEmpty())
        phone.sync { error("nothing is sent: A is back on the phone") }
        assertEquals(setOf("D", "E", "A"), phone.mapped.keys)
        assertEquals(listOf(3, 2), phone.asked)
        assertFalse(phone.promptShown)
    }

    @Test
    fun `the restore keeps a confirmed deletion while its row is gone or cannot be read, and downloads one whose row is back`() {
        val rows = linkedMapOf<String, Long?>("A" to 1L, "B" to 2L, "C" to 3L, "D" to null, "E" to 5L)
        val confirmed = setOf("A", "B", "D", "X")
        var read: Set<Long>? = null
        // A's row is back on the phone and B's is gone; D has no row; C and E are not confirmed; X is another calendar's.
        assertEquals(setOf("B"), BulkDeletionGuard.keptByRestore(rows, confirmed) { read = it; setOf(1L) })
        assertEquals(setOf(1L, 2L), read)
        // A read that fails keeps every confirmed one with a row id: each is a deletion the user confirmed.
        assertEquals(setOf("A", "B"), BulkDeletionGuard.keptByRestore(rows, confirmed) { null })
        // A calendar without a confirmed deletion reads nothing.
        assertTrue(BulkDeletionGuard.keptByRestore(rows, setOf("X")) { error("nothing to read") }.isEmpty())
        // On the phone: a confirmed deletion whose row came back before Keep's sync is downloaded again with the others,
        // and its confirmation ends, as the pass ends one whose row is back.
        val phone = Phone(FakePrefs(), account)
        phone.add(CAL, "A", "B", "C")
        phone.gone.addAll(listOf("A", "B", "C"))
        phone.sync { error("held") }
        BulkDeletionGuard.confirmHeld(phone.prefs, account)
        phone.sync { null }
        phone.add(CAL, "D", "E")
        phone.gone.addAll(listOf("D", "E"))
        phone.sync { null }
        assertEquals(listOf(3, 2), phone.asked)
        assertEquals(setOf("A", "B", "C"), phone.confirmed())
        phone.gone.remove("A")
        BulkDeletionGuard.requestRestore(phone.prefs, account)
        phone.sync { id -> if (id == "B" || id == "C") 200 else error("$id is not sent") }
        assertEquals(listOf("A", "D", "E"), phone.restored)
        assertEquals(setOf("A", "D", "E"), phone.mapped.keys)
        assertTrue(phone.confirmed().isEmpty())
        assertEquals(listOf(3, 2), phone.asked)
    }

    // ---- Where it is wired ------------------------------------------------------------------------------------------

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(src: String, signature: String): String {
        assertTrue("$signature not found", src.contains(signature))
        return src.substringAfter(signature).substringBefore("\n    }\n")
    }

    @Test
    fun `the pass reads the question after its waits, keeps an unread calendar's, and settles it at its end`() {
        val pass = squash(code(body(adapter, "private suspend fun reconcileDeletedEvents(")))
        val start = pass.indexOf("val bulk = BulkDeletionGuard.startPass(context, account.name)")
        assertTrue(pass, start > pass.indexOf("if (keyManager.getAddressEmails(account.name).isEmpty()) {"))
        assertTrue(pass, start > pass.indexOf("if (RangeTrimRunner.removalUnfinished(context, account.name)) {"))
        assertTrue(pass, pass.contains(
            "SyncLog.e(TAG, \"Failed to query existing events for calendar \$androidCalId\", e) " +
                "bulk.notRead(calMapping.protonCalendarId, eventMappings.map { it.protonEventId }) continue"
        ))
        assertTrue(pass, pass.trimEnd().endsWith("settleBulkDeletionQuestion(account, bulk)"))
        for (gone in listOf("BulkDeletionGuard.isApproved(", "BulkDeletionGuard.markPending(", "BulkDeletionGuard.clear(", "heldDeletions")) {
            assertFalse(gone, adapter.contains(gone))
        }
        val settle = squash(code(body(adapter, "private suspend fun settleBulkDeletionQuestion(")))
        // The prompt shows what is held now, unless a Keep on Proton given meanwhile answered it; else it goes.
        assertTrue(settle, settle.contains(
            "if (held > 0 && !BulkDeletionGuard.restoreRequested(context, account.name)) { " +
                "SyncNotificationHelper.showBulkDeletionPrompt(context, account.name, held) } " +
                "else { SyncNotificationHelper.cancelBulkDeletionPrompt(context, account.name) }"
        ))
    }

    @Test
    fun `a rename takes the question's prompt down under the old name, and the next sync asks under the new one`() {
        // Review finding R2-CNP-5 of the round-2 merge: the prompt's id and buttons name the account, while the question
        // moves with the bulk_del_ keys. Left up after a rename, Keep asked a restore and a sync for an account that no
        // longer exists, Delete confirmed nothing, and the next sync posted a second prompt under the new name.
        val app = squash(code(File("src/main/java/me/proton/sync/ProtonSyncApp.kt").readText().replace("\r\n", "\n")))
        val rename = app.substringAfter("fun renameParentAccount(").substringBefore("renameAccountInPrefs(oldParent.name, desired)")
        val cancel = rename.indexOf("SyncNotificationHelper.cancelBulkDeletionPrompt(this, oldParent.name)")
        // Before the rename's own work, under the old name.
        assertTrue(rename, cancel >= 0 && cancel < rename.indexOf("return try {"))
        // The question itself moves: its keys are the account's.
        for (key in listOf("bulk_del_pending_count_$account", "bulk_del_held_$account", "bulk_del_confirmed_$account")) {
            assertEquals(key.replace(account, "renamed@example.test"), SyncPreferences.renamedAccountKey(key, account, "renamed@example.test"))
        }
        // And the sync posts the prompt again while the question waits, under the account it syncs.
        val settle = squash(code(body(adapter, "private suspend fun settleBulkDeletionQuestion(")))
        assertTrue(settle, settle.contains("SyncNotificationHelper.showBulkDeletionPrompt(context, account.name, held)"))
    }

    @Test
    fun `Delete on Proton confirms the question's ids, and the paths that wipe mappings forget the question`() {
        val receiver = squash(code(File("src/main/java/me/proton/sync/calendar/BulkDeletionReceiver.kt").readText()))
        val delete = receiver.substringAfter("ACTION_DELETE -> {").substringBefore("else -> return")
        assertTrue(delete, delete.contains("val confirmed = BulkDeletionGuard.confirmHeld(context, accountName)"))
        assertTrue(delete, delete.contains("requestCalendarSync(context, account)"))
        val guard = squash(code(File("src/main/java/me/proton/sync/RemoteDeletionGuard.kt").readText()))
        val forget = guard.substringAfter("fun forgetHolds(c: Context, t: String, a: String) {").substringBefore("fun rekeyedIds(")
        assertTrue(forget, forget.contains(
            "if (t == TYPE_CALENDAR) { me.proton.sync.calendar.BulkDeletionGuard.forget(c, a) " +
                "SyncNotificationHelper.cancelBulkDeletionPrompt(c, a) "
        ))
        // The guard's old flag is written by the receiver alone, and only for a question that kept no ids.
        val src = File("src/main/java/me/proton/sync/calendar/BulkDeletionGuard.kt").readText()
        assertEquals(1, Regex("putBoolean\\(approvedKey\\(account\\), true\\)").findAll(src).count())
    }

    @Test
    fun `Keep on Proton's restore keeps the mappings of the confirmed deletions in its calendars`() {
        val restore = squash(code(body(adapter, "private suspend fun applyBulkDeletionRestore(")))
        val consume = restore.indexOf("val restoreCals = BulkDeletionGuard.restoreCalendars(context, account.name) ?: return")
        val confirmed = restore.indexOf("val confirmed = BulkDeletionGuard.confirmedIds(context, account.name)")
        val kept = restore.indexOf(
            "val rowsById = mappings.associate { it.protonEventId to it.androidEventId } " +
                "val confirmedHere = BulkDeletionGuard.keptByRestore(rowsById, confirmed) { existingEventRowIds(provider, account, it) } " +
                "val kept = HashSet(confirmedHere)"
        )
        val rows = restore.indexOf("deleteProtonRowsOfCalendar(provider, account, androidCalId, protonCalId, mappings, kept)")
        val forget = restore.indexOf("forgetRestoredMappings(account, protonCalId, mappings, kept)")
        val calendar = restore.indexOf("calendarSyncDao.deleteByProtonId(account.name, protonCalId)")
        assertTrue(restore, consume >= 0 && confirmed > consume && kept > confirmed && rows > kept && forget > rows && calendar > forget)
        // The request goes last, and a failure to delete the rows counts as rows that stay.
        assertTrue(restore, restore.trimEnd().endsWith("BulkDeletionGuard.restoreDone(context, account.name)"))
        assertTrue(restore, restore.contains("rowsStay = if (done == null) 1 else done.second + done.third"))
        assertTrue(restore, restore.indexOf("BulkDeletionGuard.endConfirmations(") in kept until rows)
        // No mapping of a restored calendar goes but through forgetRestoredMappings: all of them in one statement only
        // when none is kept, else by id, the kept ones left out.
        assertFalse(restore, restore.contains("deleteByCalendar("))
        val wipe = squash(code(body(adapter, "private suspend fun forgetRestoredMappings(")))
        assertTrue(wipe, wipe.contains(
            "if (kept.isEmpty()) { calendarEventSyncDao.deleteByCalendar(account.name, protonCalId) return } " +
                "for (chunk in mappings.map { it.protonEventId }.filter { it !in kept }.chunked(400)) { " +
                "calendarEventSyncDao.deleteByProtonIds(account.name, chunk) }"
        ))
    }
}
