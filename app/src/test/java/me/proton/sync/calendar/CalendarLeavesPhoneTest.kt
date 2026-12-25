package me.proton.sync.calendar

import kotlinx.coroutines.runBlocking
import me.proton.sync.calendar.PhoneOnlyRows.Mapped
import me.proton.sync.calendar.PhoneOnlyRows.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A calendar leaves the phone (B-038, G10): "Include external calendars" switched off left a holiday or subscribed calendar on
 * the phone, frozen. It goes by the step a calendar removed on Proton goes by. Nothing of it may reach Proton (the deletion pass
 * sends every mapping whose row is gone), nothing of the user's own may go with it (the data loss review of 2.3.2), and a step cut
 * short anywhere is finished by the next sync, or undone whole by the download once the calendar is switched on again.
 */
class CalendarLeavesPhoneTest {

    private companion object {
        const val HOLIDAYS = "holidays"
        const val OWN = "own"
        const val HOLIDAY_ROW = 7L
        const val OWN_ROW = 1L
        const val COUNTER = "counter-1"
        val ON_PROTON = listOf("h-1", "h-2")
    }

    private class CalendarMapping(val row: Long, val counter: String?)

    /** The phone's calendar storage and the app's records, each failing on the [failAt]th write. */
    private class World(var failAt: Int = Int.MAX_VALUE) : CalendarLeavesPhone.Phone, CalendarLeavesPhone.Records {
        val calendars = linkedSetOf(OWN_ROW, HOLIDAY_ROW)
        val rows = LinkedHashMap<Long, Pair<Long, Row>>()                 // row id to its calendar and itself
        val calendarMappings = linkedMapOf(OWN to CalendarMapping(OWN_ROW, COUNTER), HOLIDAYS to CalendarMapping(HOLIDAY_ROW, COUNTER))
        val eventMappings = LinkedHashMap<String, Pair<String, Mapped>>() // event to its calendar and mapping
        val marked = HashMap<Long, String>()
        val choicesForgotten = ArrayList<String>()
        var unreadable = false

        /** What another app does right after the step read the rows. */
        var meanwhile: () -> Unit = {}
        private var writes = 0

        private fun write() { if (++writes >= failAt) throw IllegalStateException("cut short at write $writes") }

        fun event(calendar: String, id: String, row: Long, inCalendar: Long = calendarMappings.getValue(calendar).row, of: (Row) -> Row = { it }) {
            rows[row] = inCalendar to of(Row(row, id, null, fingerprint = "as synced"))
            eventMappings[id] = calendar to Mapped(id, row, "as synced")
        }

        /** What the deletion pass (reconcileDeletedEvents) would send to Proton now: mapped events whose row is gone. */
        fun deletionsForProton(): Set<String> = eventMappings.filterValues { it.second.androidEventId.let { r -> r != null && r !in rows } }.keys

        /** The calendar switched on again: its next sync, as prepareCalendarJob and syncCalendarEvents go about it. */
        fun download() {
            var mapping = calendarMappings[HOLIDAYS]
            if (mapping == null) {
                val row = marked.entries.firstOrNull { it.value == HOLIDAYS && it.key in calendars }?.key ?: 99L.also { calendars += it }
                marked.remove(row)
                mapping = CalendarMapping(row, null)
            }
            if (mapping.counter != COUNTER) for (id in ON_PROTON) if (id !in eventMappings) {
                val there = rows.values.firstOrNull { it.first == mapping.row && it.second.syncId == id }?.second?.id
                val row = there ?: (1000L + rows.size).also { rows[it] = mapping.row to Row(it, id, null, fingerprint = "as synced") }
                eventMappings[id] = HOLIDAYS to Mapped(id, row, "as synced")
            }
            calendarMappings[HOLIDAYS] = CalendarMapping(mapping.row, COUNTER)
        }

        fun shown(): Set<String?> = rows.values.filter { it.first == calendarMappings[HOLIDAYS]?.row && it.first in calendars }.mapTo(HashSet()) { it.second.syncId }

        override fun rows(androidCalId: Long): List<Row> {
            if (unreadable) throw IllegalStateException("no cursor")
            return rows.values.filter { it.first == androidCalId }.map { it.second }.also { meanwhile(); meanwhile = {} }
        }
        override fun calendarsHolding(eventIds: Collection<Long>) = eventIds.mapNotNullTo(LinkedHashSet()) { rows[it]?.first }
        override fun deleteEvents(rows: Collection<Row>) = rows.forEach { row ->
            write()
            if (row.dirty || this.rows[row.id]?.second?.dirty == false) this.rows.remove(row.id)
        }
        override fun mark(androidCalId: Long, protonCalendarId: String) { write(); marked[androidCalId] = protonCalendarId }
        override suspend fun removeCalendarIfEmpty(androidCalId: Long, protonCalendarId: String): Boolean {
            write()
            if (rows.values.any { it.first == androidCalId && !it.second.deleted } || eventMappings.any { it.value.first == protonCalendarId }) return false
            calendars.remove(androidCalId)
            rows.values.removeAll { it.first == androidCalId }
            return true
        }

        override suspend fun events(protonCalendarId: String) = eventMappings.values.filter { it.first == protonCalendarId }.map { it.second }
        override suspend fun eventsOfOthers(protonCalendarId: String, eventIds: Collection<Long>) =
            eventMappings.values.filter { it.first != protonCalendarId && it.second.androidEventId in eventIds }.map { it.second }
        override suspend fun othersUse(protonCalendarId: String, androidCalId: Long) =
            calendarMappings.any { it.key != protonCalendarId && it.value.row == androidCalId }
        override suspend fun beginLeaving(protonCalendarId: String, androidCalId: Long) { write(); calendarMappings[protonCalendarId] = CalendarMapping(androidCalId, null) }
        override suspend fun forgetEvents(protonEventIds: Collection<String>) { write(); eventMappings.keys.removeAll(protonEventIds.toSet()) }
        override suspend fun forgetCalendar(protonCalendarId: String) { write(); calendarMappings.remove(protonCalendarId); choicesForgotten += protonCalendarId }

        fun take(spoken: Set<String> = emptySet()) = runBlocking {
            CalendarLeavesPhone(this@World, this@World).take(HOLIDAYS, calendarMappings[HOLIDAYS]?.row, spoken)
        }
    }

    private fun world(failAt: Int = Int.MAX_VALUE) = World(failAt).apply {
        event(OWN, "own-1", 1)
        event(HOLIDAYS, "h-1", 10)
        event(HOLIDAYS, "h-2", 11)
        rows[12] = HOLIDAY_ROW to Row(12, null, "h-2") // an excluded date of h-2, never mapped
    }

    private fun World.isGone(why: String) {
        assertEquals(why, setOf(OWN_ROW), calendars)
        assertEquals(why, setOf(1L), rows.keys)
        assertEquals(why, setOf(OWN), calendarMappings.keys)
        assertEquals(why, setOf("own-1"), eventMappings.keys)
    }

    @Test
    fun `the calendar goes with all its events, and nothing of it is left to send, the other calendars untouched`() {
        val w = world()
        assertEquals(CalendarLeavesPhone.Outcome(events = 3, stays = 0, removed = true), w.take())
        w.isGone("taken off")
        assertEquals(listOf(HOLIDAYS), w.choicesForgotten)
        w.failAt = 0
        assertNull("switched off still, at the next sync: nothing to do, and no write", w.take())
    }

    @Test
    fun `cut short at any write it leaves no deletion for Proton, and the next run finishes it, also after a Local to Remote re-sync`() {
        for (resync in listOf(false, true)) {
            var n = 1
            while (true) {
                val w = world(failAt = n)
                if (resync) w.calendarMappings.remove(HOLIDAYS) // the press drops the calendars' mappings and keeps the events'
                val cut = runCatching { w.take() }.isFailure
                val why = "cut at write $n, re-sync $resync"
                assertEquals(why, emptySet<String>(), w.deletionsForProton())
                assertTrue(why, 1L in w.rows && "own-1" in w.eventMappings)
                if (!cut) break
                w.failAt = Int.MAX_VALUE
                // The step again, and the end of that sync, which has the marked row left to delete where only that was missing.
                w.take()
                for ((row, id) in w.marked.toMap()) if (id !in w.calendarMappings) runBlocking { w.removeCalendarIfEmpty(row, id) }
                w.isGone(why)
                n++
            }
            assertTrue("every write was tried: $n", n > 8)
        }
    }

    @Test
    fun `cut short at any write and switched on again before the next sync, the calendar is whole again`() {
        var n = 1
        while (true) {
            val w = world(failAt = n)
            val cut = runCatching { w.take() }.isFailure
            w.failAt = Int.MAX_VALUE
            w.download()
            assertTrue("cut at write $n: ${w.shown()}", w.shown().containsAll(ON_PROTON))
            assertEquals("cut at write $n", emptySet<String>(), w.deletionsForProton())
            assertEquals("cut at write $n: each once", ON_PROTON.size, w.rows.values.count { it.second.syncId in ON_PROTON })
            if (!cut) break
            n++
        }
        assertTrue("every write was tried: $n", n > 8)
    }

    @Test
    fun `rows that cannot be read change nothing`() {
        val w = world().apply { unreadable = true; failAt = 0 }
        assertTrue(runCatching { w.take() }.isFailure)
        assertEquals(4, w.rows.size)
        assertEquals(3, w.eventMappings.size)
    }

    // ---- What is the user's own ----

    @Test
    fun `an event asked about, re-keyed or kept stays with its dates and its mapping, and goes only once Delete is the answer`() {
        val w = world()
        w.event(HOLIDAYS, "mine", 20)                        // of a personal calendar of that name, deleted on Proton
        w.rows[21] = HOLIDAY_ROW to Row(21, null, "mine")    // an excluded date of it
        w.take(spoken = setOf("mine"))
        assertEquals(setOf(1L, 20L, 21L), w.rows.keys)
        assertEquals(setOf("own-1", "mine"), w.eventMappings.keys)
        assertEquals(mapOf(HOLIDAY_ROW to HOLIDAYS), w.marked)
        assertTrue(HOLIDAY_ROW in w.calendars)
        // Not answered, or answered with Keep on phone: every later sync leaves it, without a write.
        w.failAt = 0
        assertNull(w.take(spoken = setOf("mine")))
        // Delete from phone: no longer spoken of, it goes, and the calendar row with it.
        w.failAt = Int.MAX_VALUE
        assertTrue(w.take()!!.removed)
        w.isGone("answered")
    }

    @Test
    fun `an event known only by the Proton id its row carries stays, as after a start-over`() {
        val w = world()
        w.eventMappings.keys.removeAll(setOf("h-1", "h-2"))
        w.take(spoken = setOf("h-2"))
        assertEquals(setOf(1L, 11L, 12L), w.rows.keys)
        assertTrue(HOLIDAY_ROW in w.calendars)
    }

    @Test
    fun `a change Proton does not have stays with its series, a mark no app made does not keep a row`() {
        fun left(change: (Row) -> Row) = world().apply {
            event(HOLIDAYS, "h-3", 30, of = change)
            rows[31] = HOLIDAY_ROW to Row(31, null, "h-3")
            take()
        }.rows.keys - 1L
        assertEquals("edited and not sent", setOf(30L, 31L), left { it.copy(dirty = true, changedByApp = true) })
        assertEquals("a refused edit kept here", setOf(30L, 31L), left { it.copy(fingerprint = "as edited") })
        assertEquals("as synced", emptySet<Long>(), left { it })
        assertEquals("marked by a Local to Remote re-sync or the provider", emptySet<Long>(), left { it.copy(dirty = true) })
        assertEquals("deleted here", emptySet<Long>(), left { it.copy(dirty = true, changedByApp = true, deleted = true) })
        // One date changed on the phone keeps the series it belongs to, or it would stand alone.
        val w = world()
        w.rows[13] = HOLIDAY_ROW to Row(13, null, "h-2", dirty = true, changedByApp = true)
        w.take()
        assertEquals(setOf(1L, 11L, 12L, 13L), w.rows.keys)
        assertTrue("h-2" in w.eventMappings)
    }

    @Test
    fun `an event that exists only on this phone keeps the calendar's row, marked as this calendar's`() {
        val w = world()
        w.rows[20] = HOLIDAY_ROW to Row(20, null, null)
        assertEquals(CalendarLeavesPhone.Outcome(events = 3, stays = 1, removed = false), w.take())
        assertEquals(setOf(1L, 20L), w.rows.keys)
        assertEquals(mapOf(HOLIDAY_ROW to HOLIDAYS), w.marked)
        assertFalse("unmapped, so no upload takes that event anywhere", HOLIDAYS in w.calendarMappings)
        w.failAt = 0
        assertNull("nothing more at the next sync", w.take())
        val gone = world()
        gone.rows[20] = HOLIDAY_ROW to Row(20, null, null, deleted = true)
        assertTrue("a tombstone is nothing to keep a calendar for", gone.take()!!.removed)
    }

    @Test
    fun `an event another app makes or changes while the step runs stays`() {
        val made = world()
        made.meanwhile = { made.rows[40] = HOLIDAY_ROW to Row(40, null, null, dirty = true, changedByApp = true) }
        assertFalse(made.take()!!.removed)
        assertEquals(setOf(1L, 40L), made.rows.keys)
        assertTrue(HOLIDAY_ROW in made.calendars)
        val changed = world()
        changed.meanwhile = { changed.rows[10] = HOLIDAY_ROW to Row(10, "h-1", null, dirty = true, changedByApp = true) }
        assertFalse(changed.take()!!.removed)
        assertEquals(setOf(1L, 10L), changed.rows.keys)
        assertEquals(emptySet<String>(), changed.deletionsForProton())
    }

    @Test
    fun `a row shared with another calendar loses only what is known as this calendar's`() {
        val w = world()
        w.event(OWN, "own-2", 30, inCalendar = HOLIDAY_ROW)
        w.rows[31] = HOLIDAY_ROW to Row(31, null, "own-2")
        w.rows[32] = HOLIDAY_ROW to Row(32, "whose", null)
        w.take()
        assertEquals(setOf(1L, 30L, 31L, 32L), w.rows.keys)
        assertEquals(setOf(OWN_ROW, HOLIDAY_ROW), w.calendars)
        assertEquals("not this calendar's to take back", emptyMap<Long, String>(), w.marked)
        assertEquals(emptySet<String>(), w.deletionsForProton())
    }

    @Test
    fun `only the two known types are external`() {
        assertEquals(listOf(1, 2), (-1..9).filter { CalendarLeavesPhone.isExternal(it) })
    }

    @Test
    fun `Delete from phone takes the whole series, an occurrence changed here with it, and a leftover of a series gone keeps nothing`() {
        val w = world()
        w.rows[13] = HOLIDAY_ROW to Row(13, null, "h-2", dirty = true, changedByApp = true) // an occurrence the user deleted
        assertEquals("not answered", setOf(10L, 11L, 12L, 13L) - 10L, PhoneOnlyRows.usersOwn(w.rows(HOLIDAY_ROW), w.eventMappings.values.map { it.second }, setOf("h-2")))
        assertTrue(runBlocking { CalendarLeavesPhone(w, w).take(HOLIDAYS, HOLIDAY_ROW, emptySet(), answered = setOf("h-2")) }!!.removed)
        w.isGone("answered")
        // The confirmed pass took the series before, row and mapping: its occurrence is no event of its own.
        val left = listOf(Row(13, null, "h-2", dirty = true, changedByApp = true))
        assertEquals(emptySet<Long>(), PhoneOnlyRows.usersOwn(left, emptyList(), emptySet()))
        // Not where the calendar is downloaded again, the series with it: a restore done twice finds its mapping forgotten.
        assertEquals(setOf(13L), PhoneOnlyRows.usersOwn(left, emptyList(), emptySet(), comesBack = true))
        // While the series is still mapped, its row lost to a glitch, the change is the user's, and so is one of an event of its own.
        assertEquals(setOf(13L), PhoneOnlyRows.usersOwn(left, listOf(Mapped("h-2", 11)), emptySet()))
        assertEquals(setOf(14L), PhoneOnlyRows.usersOwn(listOf(Row(14, "edit", "h-2", dirty = true, changedByApp = true)), emptyList(), emptySet()))
    }

    @Test
    fun `in a subscribed or holiday calendar a reminder keeps no event, changed content does`() {
        val mapped = listOf(Mapped("h-1", 10, "as synced"))
        fun own(row: Row, feed: Boolean) = PhoneOnlyRows.usersOwn(listOf(row), mapped, emptySet(), feed = feed).isNotEmpty()
        val reminder = Row(10, "h-1", null, dirty = true, changedByApp = true, fingerprint = "as synced")
        assertFalse(own(reminder, feed = true))
        assertTrue("elsewhere it is a change to send", own(reminder, feed = false))
        for (feed in listOf(true, false)) assertTrue(own(reminder.copy(fingerprint = "as edited"), feed))
        assertTrue("what was synced is not known", PhoneOnlyRows.usersOwn(listOf(reminder), emptyList(), emptySet(), feed = true).isNotEmpty())
    }

    // ---- The restore that downloads a calendar again ("Keep on Proton") ----

    /**
     * The restore of a calendar in which "kept" is the user's own, then a sync in which the calendar is found again: by its mapping, or
     * without one by its name, which gives it another row where the name could not be read, changed, or is another calendar's
     * too. What the deletion pass, looking in the calendar's row, then takes for deleted on the phone.
     */
    private fun deletedOnProtonAfterRestore(keepsMapping: (rowsStay: Int, eventsStay: Int) -> Boolean): Set<String> {
        val rowOf = linkedMapOf("kept" to 20L, "plain" to 21L)
        val inRow = hashMapOf(20L to HOLIDAY_ROW)                 // the restore took 21 and left 20
        rowOf.remove("plain")
        val calendarRow = if (keepsMapping(1, 1)) HOLIDAY_ROW else 99L
        rowOf["plain"] = 30L.also { inRow[it] = calendarRow }     // downloaded again
        return rowOf.filterValues { inRow[it] != calendarRow }.keys
    }

    @Test
    fun `a restored calendar keeps its row while anything of the user's is in it, or the deletion pass deletes that on Proton`() {
        assertEquals("through 893f953b", setOf("kept"), deletedOnProtonAfterRestore { _, _ -> false })
        assertEquals(emptySet<String>(), deletedOnProtonAfterRestore(CalendarLeavesPhone::restoredKeepsMapping))
        assertTrue("an event only on this phone, a guest's own exclusion", CalendarLeavesPhone.restoredKeepsMapping(rowsStay = 1, eventsStay = 0))
        assertTrue("the rows could not all be deleted", CalendarLeavesPhone.restoredKeepsMapping(rowsStay = 0, eventsStay = 1))
        assertFalse("nothing left, its row may be gone too", CalendarLeavesPhone.restoredKeepsMapping(0, 0))
        val restore = body("private suspend fun applyBulkDeletionRestore(")
        val steps = listOf(
            "leavingRecords(account).beginLeaving(protonCalId, androidCalId)",
            "deleteProtonRowsOfCalendar(",
            "rowsStay = if (done == null) 1 else done.second + done.third",
            "forgetRestoredMappings(account, protonCalId, mappings, kept)",
            "if (!CalendarLeavesPhone.restoredKeepsMapping(rowsStay, eventsStay = (kept - confirmedHere).size)) { calendarSyncDao.deleteByProtonId(account.name, protonCalId) }"
        ).map { restore.indexOf(it) }
        assertEquals(restore, steps.sorted(), steps)
        assertTrue(restore, steps.first() >= 0)
        assertEquals(restore, 1, Regex("calendarSyncDao\\.deleteByProtonId\\(").findAll(restore).count())
    }

    // ---- Where the sync runs it ----

    private val adapter by lazy { File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n") }

    private fun body(signature: String): String {
        assertEquals(signature, 2, adapter.split(signature).size)
        return adapter.substringAfter(signature).substringBefore("\n    }\n").lines().filterNot { it.trim().startsWith("//") }
            .joinToString(" ").replace(Regex("\\s+"), " ")
    }

    @Test
    fun `switched-off calendars leave before anything reads the phone's calendars, only by a list Proton gave, and ask only for what is gone from Proton`() {
        val sync = body("private suspend fun performCalendarSync(")
        val order = listOf(
            "val calendars = fetchCalendarList( account = account, syncResult = syncResult ) ?: return",
            "StartOverEvents.linkCalendars(",
            "val shown = calendarsOfThisPhone(account, provider, calendars, includeExternal, syncResult)",
            "val existingCalMappings = calendarSyncDao.getAllByAccount(account.name)",
            "for (calInfo in shown) {",
            "reconcileDeletedEvents(account, provider, syncResult)",
            "uploadDirtyEvents(account, provider, syncResult, calendars)",
            "removeCalendarsGoneFromServer(",
        ).map { sync.indexOf(it) }
        assertEquals(sync, order.sorted(), order)
        assertTrue(sync, order.first() >= 0)
        // One that could not be taken off is still a calendar Proton lists, never one "removed on Proton" to ask about.
        assertTrue(sync, sync.contains("listedCalIds = allServerCalIds, shownCalIds = shown.mapTo(HashSet()) { it.id }"))
        assertTrue(sync, sync.contains("val allServerCalIds = calendars.map { it.id }.toSet()"))
        assertTrue(body("private suspend fun removeCalendarsGoneFromServer(").contains("if (protonId in listedCalIds || androidCalId == null) continue"))
        val shown = body("private suspend fun calendarsOfThisPhone(")
        // One of a type nobody knows yet is neither synced while the switch is off nor taken off.
        assertTrue(shown, shown.contains("if (includeExternal) return calendars for (calendar in calendars) { if (!CalendarLeavesPhone.isExternal(calendar.type)) continue try {"))
        assertTrue(shown, shown.endsWith("return calendars.filter { it.type == 0 }"))
        // An open question stays, a failure fails the run, and what is gone from Proton is asked about before anything goes.
        assertFalse(shown, shown.contains("forgetPending"))
        assertTrue(shown, shown.contains("calendarNotTakenOff(account, calendar.id, syncResult, e)"))
        assertTrue(shown, shown.indexOf("askAboutGone(account, provider, calendar)") in 0 until shown.indexOf("takeCalendarOffPhone("))
        assertTrue(body("private fun calendarNotTakenOff(").contains("syncResult.stats.numIoExceptions++"))
        assertTrue(body("private suspend fun removeCalendarsGoneFromServer(").contains("calendarNotTakenOff(account, protonId, syncResult, e)"))
    }

    @Test
    fun `the calendar gone from Proton and the switched-off one go by the same step, and the restore by its definition`() {
        for (caller in listOf("private suspend fun removeCalendarsGoneFromServer(", "private suspend fun calendarsOfThisPhone(")) {
            assertTrue(caller, body(caller).contains("takeCalendarOffPhone(account, provider, "))
        }
        // And the restore that downloads a calendar again keeps what is the user's own by the same definition.
        val restore = body("private fun deleteProtonRowsOfCalendar(")
        assertTrue(restore, restore.contains("val own = PhoneOnlyRows.usersOwn( rows, mapped, eventsSpokenOf(account), answered = "))
        assertTrue(restore, restore.contains("PhoneOnlyRows.Restore.DELETE -> if (row.id in own) stayed++ else fromProton.add(row)"))
        assertTrue(restore, restore.contains("mapped.filter { it.androidEventId in own }.mapTo(kept) { it.protonEventId }"))
    }

    @Test
    fun `the user's own are those asked about, kept, re-keyed or held, until Delete is the answer`() {
        val spoken = body("private fun eventsSpokenOf(")
        assertTrue(spoken, spoken.contains(
            "val open = RemoteDeletionGuard.pendingIds(context, gType, account.name) + RemoteDeletionGuard.rekeyedIds(context, account.name) " +
                "return open - RemoteDeletionGuard.confirmedIds(context, gType, account.name) + " +
                "RemoteDeletionGuard.keptIds(context, gType, account.name) + EventConflictGuard.heldIds(context, account.name)"
        ))
        // After a start-over Proton's list tells which of the rows it has no more, and they get their mappings.
        val ask = body("private suspend fun askAboutGone(")
        // Asked before the link, after which the calendar is not looked at again: cut short in between, they went unasked.
        assertTrue(ask, ask.indexOf("RemoteDeletionGuard.addPending(context, gType, account.name, gone)") in 0 until ask.indexOf("StartOverEvents.link("))
        assertTrue(ask, ask.contains("id.isNotBlank() && id !in ids } } - answered"))
        assertTrue(ask, ask.contains("filterTo(HashSet()) { it in rekeyed } - answered"))
        assertTrue(ask, ask.contains("throw java.io.IOException("))
    }

    @Test
    fun `an emptied read-only row no calendar uses goes while a calendar is switched off`() {
        val settle = body("private suspend fun settleKeptCalendarRows(")
        assertTrue(settle, settle.contains("if (switchedOff) removeEmptyReadOnlyRows(provider, account, mappedRows + kept.keys)"))
        val remove = body("private fun removeEmptyReadOnlyRows(")
        assertTrue(remove, remove.contains("if (row in inUse || calendarRowCount(provider, account, row) != 0 || phoneOnlyRowCount(provider, account, row) != 0) continue"))
        assertTrue(remove, remove.contains("CalendarContract.Calendars.CAL_ACCESS_READ"))
    }
}
