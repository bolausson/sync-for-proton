package me.proton.sync.contacts.filter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterRemovalPlanTest {

    @Test
    fun `a rescued contact is never asked about again`() {
        // The regression: "kept" is recorded in stillExcluded but not in toAsk. Holding stillExcluded put the
        // rescued id back into the pending set on the next sync, so the prompt returned for ever.
        val plan = planFilterRemovals(
            pending = emptySet(),
            stillExcluded = setOf("rescued", "fresh"),
            toAsk = setOf("fresh"),
            confirmed = emptySet()
        )
        assertEquals(setOf("fresh"), plan.ask)
        assertFalse("rescued" in plan.ask)
        assertEquals(emptySet<String>(), plan.delete)
        assertFalse(plan.clear)
    }

    @Test
    fun `a rescued contact is never deleted, even when a confirmation names it`() {
        // The data-loss shape: the id is in a confirmed set from before the fix, and the user confirms a
        // removal. It must still not be deleted, because it is not something we may ask about.
        val plan = planFilterRemovals(
            pending = emptySet(),
            stillExcluded = setOf("rescued", "fresh"),
            toAsk = setOf("fresh"),
            confirmed = setOf("rescued", "fresh")
        )
        assertEquals(setOf("fresh"), plan.delete)
        assertFalse("rescued" in plan.delete)
    }

    @Test
    fun `a confirmation cannot be widened by a rule edited after the prompt`() {
        // "newly excluded" was never in the prompt the user answered, so it is asked about, not deleted. Since 2.2.10 in
        // the same sync: until then nothing was asked while an answer stood.
        val plan = planFilterRemovals(
            pending = emptySet(),
            stillExcluded = setOf("asked", "newly excluded"),
            toAsk = setOf("asked", "newly excluded"),
            confirmed = setOf("asked")
        )
        assertEquals(setOf("asked"), plan.delete)
        assertEquals(setOf("newly excluded"), plan.ask)
        assertFalse(plan.clear)
    }

    @Test
    fun `a confirmed removal is carried out and nothing is left to ask`() {
        // The answer covered everything excluded: the question goes, whatever the removal does (a failed one stays
        // confirmed, FilterRemovalFailures, and is tried again at the next sync without asking).
        val plan = planFilterRemovals(
            pending = emptySet(),
            stillExcluded = setOf("a", "b"),
            toAsk = setOf("a", "b"),
            confirmed = setOf("a", "b", "released")
        )
        assertEquals(setOf("a", "b"), plan.delete)
        assertEquals(emptySet<String>(), plan.ask)
        assertTrue(plan.clear)
    }

    @Test
    fun `holds are released when the rules no longer exclude the contact`() {
        val plan = planFilterRemovals(
            pending = setOf("released", "still"),
            stillExcluded = setOf("still"),
            toAsk = setOf("still"),
            confirmed = emptySet()
        )
        assertEquals(setOf("released"), plan.prune)
        assertEquals(setOf("still"), plan.ask)
    }

    @Test
    fun `nothing to ask clears the guard even while contacts stay excluded`() {
        // Every excluded contact is rescued: there is no question to put, so the prompt must go away
        // rather than be re-posted with a count of zero.
        val plan = planFilterRemovals(
            pending = setOf("rescued"),
            stillExcluded = setOf("rescued"),
            toAsk = emptySet(),
            confirmed = emptySet()
        )
        assertTrue(plan.clear)
        assertEquals(emptySet<String>(), plan.ask)
        assertEquals(emptySet<String>(), plan.delete)
        // The rescued id is still excluded, so its hold is not pruned on that basis; clearing covers it.
        assertEquals(emptySet<String>(), plan.prune)
    }

    @Test
    fun `an inactive filter with nothing excluded clears and asks nothing`() {
        val plan = planFilterRemovals(emptySet(), emptySet(), emptySet(), confirmed = emptySet())
        assertTrue(plan.clear)
        assertEquals(emptySet<String>(), plan.prune)
        assertEquals(emptySet<String>(), plan.ask)
        assertEquals(emptySet<String>(), plan.delete)
    }

    @Test
    fun `the three outputs never overlap and never invent an id`() {
        val pending = setOf("a", "b", "c")
        val stillExcluded = setOf("b", "c", "d")
        val toAsk = setOf("c", "d")
        for (confirmed in listOf(pending, setOf("d", "x"), emptySet())) {
            val plan = planFilterRemovals(pending, stillExcluded, toAsk, confirmed)
            assertTrue(plan.prune.all { it in pending })
            assertTrue(plan.ask.all { it in toAsk })
            assertTrue(plan.delete.all { it in toAsk && it in confirmed })
            assertTrue(plan.ask.intersect(plan.delete).isEmpty())
            assertTrue(plan.prune.intersect(plan.ask).isEmpty())
            assertEquals(toAsk, plan.ask + plan.delete)
            assertEquals(plan.ask.isEmpty(), plan.clear)
        }
    }
}
