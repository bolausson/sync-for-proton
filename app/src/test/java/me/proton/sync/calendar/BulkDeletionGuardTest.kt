package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bulk-deletion guard's rules ([BulkDeletionGuard.isSuspicious]) with the local count it is given since 2.2.0:
 * only mapped rows still on the phone ([BulkDeletionGuard.mappedRowsPresent]). An event that exists only on the phone,
 * held for the user's choice or kept there, used to count as local, which switched the whole-calendar rule off for a
 * calendar whose every synced event had vanished. And since 2.2.10 (B-020) the plan of one calendar
 * ([BulkDeletionGuard.planCalendar]): the deletions the user confirmed go without asking again, the others are judged
 * on their own. The question over several syncs is BulkDeletionApprovalTest's. Made-up ids only.
 */
class BulkDeletionGuardTest {

    @Test
    fun `only mapped rows still on the phone are counted, each once`() {
        assertEquals(2, BulkDeletionGuard.mappedRowsPresent(listOf(1L, 2L, 3L), setOf(1L, 2L, 50L, 51L)))
        assertEquals(0, BulkDeletionGuard.mappedRowsPresent(listOf(1L), setOf(50L, 51L)))
        assertEquals(1, BulkDeletionGuard.mappedRowsPresent(listOf(1L, 1L), setOf(1L)))
        assertEquals(0, BulkDeletionGuard.mappedRowsPresent(emptyList(), setOf(1L)))
    }

    @Test
    fun `a calendar whose only synced event vanished is held although phone-only rows remain`() {
        val existing = setOf(50L, 51L)                 // a waiting and a kept event, never on Proton
        val present = BulkDeletionGuard.mappedRowsPresent(listOf(9L), existing)
        assertTrue(BulkDeletionGuard.isSuspicious(deletedCount = 1, localCount = present, totalMappings = 1))
        // Counted the old way, the two phone-only rows hid it.
        assertFalse(BulkDeletionGuard.isSuspicious(deletedCount = 1, localCount = existing.size, totalMappings = 1))
    }

    @Test
    fun `a confirmed deletion goes without asking again, and the others are judged on their own`() {
        // B-020, 2.2.10: twelve synced events gone from the phone, three of them confirmed with Delete on Proton and
        // refused by Proton since. The nine others are still a whole-calendar deletion: held, while the three go.
        val missing = (1..12).map { "e$it" }
        val confirmed = setOf("e1", "e2", "e3")
        val plan = BulkDeletionGuard.planCalendar(missing, confirmed, approveAll = false, present = 0, total = 12)
        assertEquals(listOf("e1", "e2", "e3"), plan.send.toList())
        assertEquals((4..12).map { "e$it" }, plan.hold.toList())
        assertEquals(3, plan.confirmed)
        // Only confirmed ones missing: they go, and nothing is asked, also when they are the whole calendar.
        val only = BulkDeletionGuard.planCalendar(listOf("e2", "e1"), confirmed, approveAll = false, present = 0, total = 2)
        assertEquals(listOf("e2", "e1"), only.send.toList())
        assertTrue(only.hold.isEmpty())
        assertEquals(2, only.confirmed)
        // A small deletion beside confirmed ones goes with them, unasked, as any small one does.
        val small = BulkDeletionGuard.planCalendar(listOf("e1", "x1", "x2"), confirmed, approveAll = false, present = 40, total = 43)
        assertEquals(listOf("e1", "x1", "x2"), small.send.toList())
        assertTrue(small.hold.isEmpty())
        assertEquals(1, small.confirmed)
        // Nothing confirmed: the rule of 2.2.9, all held or all sent.
        val none = BulkDeletionGuard.planCalendar(missing, emptySet(), approveAll = false, present = 0, total = 12)
        assertTrue(none.send.isEmpty())
        assertEquals(missing, none.hold.toList())
        assertEquals(0, none.confirmed)
        // An answer to a question asked without ids (2.2.9) sends every missing event of its calendar.
        val legacy = BulkDeletionGuard.planCalendar(missing, emptySet(), approveAll = true, present = 0, total = 12)
        assertEquals(missing, legacy.send.toList())
        assertTrue(legacy.hold.isEmpty())
        assertEquals(12, legacy.confirmed)
    }

    @Test
    fun `the others are judged against the calendar as the user kept it, without the confirmed deletions`() {
        // 100 mapped, 60 confirmed and still refused by Proton, 20 others vanish, 20 rows left: of the 40 events the user
        // kept, half vanished at once, which is held. Counted against all 100 it was not a bulk deletion at all.
        val confirmed = (1..60).map { "c$it" }.toSet()
        val others = (1..20).map { "o$it" }
        val plan = BulkDeletionGuard.planCalendar(confirmed.toList() + others, confirmed, approveAll = false, present = 20, total = 100)
        assertEquals(confirmed, plan.send)
        assertEquals(others.toSet(), plan.hold)
        assertFalse(BulkDeletionGuard.isSuspicious(20, 20, 100))
        // The last row of such a calendar gone too: the whole calendar the user kept vanished, held whatever its size.
        val last = BulkDeletionGuard.planCalendar(confirmed.toList() + "o1", confirmed, approveAll = false, present = 0, total = 61)
        assertEquals(setOf("o1"), last.hold)
    }

    @Test
    fun `the other rules are unchanged`() {
        assertFalse(BulkDeletionGuard.isSuspicious(0, 0, 5))
        assertFalse(BulkDeletionGuard.isSuspicious(3, 7, 10))
        assertFalse(BulkDeletionGuard.isSuspicious(BulkDeletionGuard.ABS_MIN - 1, 1, BulkDeletionGuard.ABS_MIN))
        assertTrue(BulkDeletionGuard.isSuspicious(BulkDeletionGuard.ABS_MIN, 10, 20))
        assertFalse(BulkDeletionGuard.isSuspicious(BulkDeletionGuard.ABS_MIN, 30, 40))
        assertFalse(BulkDeletionGuard.isSuspicious(1, 0, 0))
    }
}
