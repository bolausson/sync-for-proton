package me.proton.sync.calendar

import android.provider.CalendarContract.Events
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * "Keep Proton's" on an edited occurrence whose deletion on the phone an upload had begun and not finished (2.2.10, review
 * finding R13-UI-1). That upload had taken the row's _SYNC_ID off for the series' update (CancelledSingleEdits). The answer
 * cleared the row's DIRTY alone, so it was clean, cancelled and without an id: one of the download's placeholders by every
 * test. The series' next download deleted it, and the deletion pass, finding a mapping without a row, deleted on Proton the
 * event the user had just chosen to keep. The rows here are on a real SQLite, written and selected by the app's own rules in
 * the order a phone runs them; then where each is wired, read from the sources. Made-up ids and times only.
 */
class KeepProtonsAnswerTest {

    private companion object {
        const val CALENDAR = 5L
        const val SERIES = 1L
        const val EDIT = 2L
        const val INSTANCE = 1_797_325_200_000L
        const val WEEK = 7 * 86_400_000L
    }

    private fun source(name: String) = File("src/main/java/me/proton/sync/calendar/$name.kt").readText().replace("\r\n", "\n")

    private val adapter by lazy { source("CalendarSyncAdapter") }

    /** The code of the function that starts with [signature] in [text], up to its closing brace at four spaces, without comments, squashed. */
    private fun body(signature: String, text: String = adapter): String {
        assertTrue("$signature not found", text.contains(signature))
        return text.substringAfter(signature).substringBefore("\n    }\n").lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }.replace(Regex("\\s+"), " ")
    }

    /** A series and one edited occurrence of it, both synced, and the rows their mappings name. */
    private val mapped = mapOf(SERIES to "made-up-series", EDIT to "made-up-edit")

    private fun phone() = EventRowsOnSqlite().apply {
        insert(SERIES, Events.CALENDAR_ID to CALENDAR, Events._SYNC_ID to "made-up-series", Events.TITLE to "Weekly", Events.STATUS to 1, Events.RRULE to "FREQ=WEEKLY")
        insert(
            EDIT, Events.CALENDAR_ID to CALENDAR, Events._SYNC_ID to "made-up-edit", Events.TITLE to "Moved", Events.STATUS to 1,
            Events.ORIGINAL_ID to SERIES, Events.ORIGINAL_SYNC_ID to "made-up-series", Events.ORIGINAL_INSTANCE_TIME to INSTANCE
        )
    }

    /** The occurrence cancelled in a calendar app, then the upload that takes its id off and gets no further (clearSingleEditSyncId). */
    private fun EventRowsOnSqlite.deletionBegun() {
        write(EDIT, mapOf(Events.STATUS to Events.STATUS_CANCELED, Events.DIRTY to 1))
        assertEquals(CancelledSingleEdits.Action.DELETE, CancelledSingleEdits.action(true, value(EDIT, Events._SYNC_ID), "now", "then", organizer = 1))
        write(EDIT, mapOf(Events._SYNC_ID to null, Events.DIRTY to 1))
    }

    /** The purge of the series' placeholders as the download runs it: the rows it looks for a mapping of, then the delete. */
    private fun EventRowsOnSqlite.purge(tracked: Set<Long> = ids(PlaceholderPurge.unlinked(CALENDAR, "made-up-series")).filterTo(HashSet()) { it in mapped }): Int =
        delete(PlaceholderPurge.selection(CALENDAR, "made-up-series", keepOwn = true, tracked = tracked))

    /** The events the deletion pass would delete on Proton (reconcileDeletedEvents): mappings whose row is gone. */
    private fun EventRowsOnSqlite.sentAsDeleted(): List<String> = mapped.filterKeys { it !in all() }.values.toList()

    @Test
    fun `the event the user chose to keep stays on Proton`() = phone().use { rows ->
        rows.deletionBegun()
        // The occurrence changed in Proton web meanwhile, the prompt, and its button. The rows' mappings play no part in it.
        rows.write(EDIT, EventConflictGuard.droppedEdit(rows.value(EDIT, Events._SYNC_ID), rows.value(EDIT, Events.STATUS), "made-up-edit", mapped = mapped[EDIT] == "made-up-edit"))
        assertEquals("0", rows.value(EDIT, Events.DIRTY))
        assertEquals("made-up-edit", rows.value(EDIT, Events._SYNC_ID))
        // And there on the phone too: Proton's copy of an edit this app made has no STATUS to bring it back with.
        assertEquals(Events.STATUS_CONFIRMED.toString(), rows.value(EDIT, Events.STATUS))
        // The series comes down first: nothing of the answer's row goes, by its id alone as by its mapping.
        assertEquals(0, rows.purge(tracked = emptySet()))
        assertEquals(0, rows.purge())
        assertEquals(emptyList<String>(), rows.sentAsDeleted())
    }

    @Test
    fun `the purge leaves a row a mapping names, whatever the row looks like`() = phone().use { rows ->
        rows.deletionBegun()
        // As the answer left it before: clean, cancelled, no id. Also one whose id could not be written back.
        rows.write(EDIT, mapOf(Events.DIRTY to 0))
        // By its columns it is a placeholder, and without the mapping it went.
        assertEquals(listOf(EDIT), rows.ids(PlaceholderPurge.selection(CALENDAR, "made-up-series", keepOwn = true, tracked = emptySet())))
        assertEquals(0, rows.purge())
        assertEquals(emptyList<String>(), rows.sentAsDeleted())
        // The orphan sweep, should the series' own row be gone from the phone, leaves it for the same reason.
        val edit = OrphanPlaceholders.Row(EDIT, null, "made-up-series", SERIES, Events.STATUS_CANCELED, dirty = false, originalInstance = INSTANCE)
        assertEquals(setOf(EDIT), OrphanPlaceholders.pick(listOf(edit)))
        assertEquals(emptySet<Long>(), OrphanPlaceholders.pick(listOf(edit), mappedIds = mapped.keys))
        assertEquals("as the stacked ones do", emptySet<Long>(), StackedPlaceholders.pick(listOf(edit, edit.copyAs(9L)), mapped.keys + 9L))
    }

    private fun OrphanPlaceholders.Row.copyAs(id: Long) = OrphanPlaceholders.Row(id, syncId, originalSyncId, originalId, status, dirty, originalInstance, marked)

    @Test
    fun `the purge still takes the download's own placeholders, and nothing else of the series`() = phone().use { rows ->
        fun cancelled(id: Long, week: Int, vararg more: Pair<String, Any?>) = rows.insert(
            id, Events.CALENDAR_ID to CALENDAR, Events.STATUS to Events.STATUS_CANCELED, Events.ORIGINAL_ID to SERIES,
            Events.ORIGINAL_SYNC_ID to "made-up-series", Events.ORIGINAL_INSTANCE_TIME to INSTANCE + week * WEEK, *more
        )
        cancelled(10, 1)                                                                     // a placeholder of the download's
        cancelled(11, 2, Events.DIRTY to 1)                                                  // deleted on the phone, not sent yet
        cancelled(12, 3, GuestExclusions.MARK_COLUMN to GuestExclusions.MARK)                // a guest's own exclusion
        cancelled(13, 4, Events._SYNC_ID to "made-up-cancelled-edit")                        // Proton's own cancelled single edit
        rows.insert(14, Events.CALENDAR_ID to 6L, Events.STATUS to 2, Events.ORIGINAL_SYNC_ID to "made-up-series") // another calendar's
        rows.insert(15, Events.CALENDAR_ID to CALENDAR, Events.STATUS to 2, Events.ORIGINAL_SYNC_ID to "made-up-other") // another series'
        assertEquals("every row without an id is asked about", listOf(10L, 11L, 12L), rows.ids(PlaceholderPurge.unlinked(CALENDAR, "made-up-series")))
        assertEquals(1, rows.purge())
        assertEquals(setOf(SERIES, EDIT, 11L, 12L, 13L, 14L, 15L), rows.all())
        // The series gone, or no longer repeating: the guest's own exclusions go with it.
        assertEquals(1, rows.delete(PlaceholderPurge.selection(CALENDAR, "made-up-series", keepOwn = false, tracked = setOf(11L, 13L))))
        assertEquals(setOf(SERIES, EDIT, 11L, 13L, 14L, 15L), rows.all())
    }

    @Test
    fun `a row that has its Proton id keeps the one it has, and only the mapped row gets one`() {
        for (status in listOf(null, "0", "1")) {
            assertEquals(mapOf(Events.DIRTY to 0), EventConflictGuard.droppedEdit("made-up-edit", status, "made-up-edit", mapped = true))
            assertEquals("never another event's", mapOf(Events.DIRTY to 0), EventConflictGuard.droppedEdit("made-up-other", status, "made-up-edit", mapped = true))
            for (none in listOf(null, "", " ")) {
                assertEquals(mapOf(Events.DIRTY to 0, Events._SYNC_ID to "made-up-edit"), EventConflictGuard.droppedEdit(none, status, "made-up-edit", mapped = true))
                // A prompt older than a cleared calendar storage: its row id may name another event's row now.
                assertEquals(mapOf(Events.DIRTY to 0), EventConflictGuard.droppedEdit(none, status, "made-up-edit", mapped = false))
            }
        }
    }

    @Test
    fun `a cancelled row the user keeps Proton's version of is there again, and no other row's status changes`() {
        val back = mapOf(Events.DIRTY to 0, Events.STATUS to Events.STATUS_CONFIRMED)
        assertEquals(back, EventConflictGuard.droppedEdit("made-up-edit", "2", "made-up-edit", mapped = true))
        assertEquals(back + (Events._SYNC_ID to "made-up-edit"), EventConflictGuard.droppedEdit(null, "2", "made-up-edit", mapped = true))
        assertEquals("not the mapping's row", mapOf(Events.DIRTY to 0), EventConflictGuard.droppedEdit("made-up-edit", "2", "made-up-edit", mapped = false))
    }

    @Test
    fun `the answer writes the flag and the id in one update, and the upload takes the id off only while the row waits`() {
        val receiver = source("EventConflictReceiver")
        assertTrue(body("private fun keepProtons(", receiver).contains("clearDirty(context, accountName, protonEventId, androidEventId)"))
        val clear = body("private fun clearDirty(", receiver)
        val read = clear.indexOf("val (syncId, status) = context.contentResolver .query(uri, arrayOf(CalendarContract.Events._SYNC_ID, CalendarContract.Events.STATUS), null, null, null)")
        val mapped = clear.indexOf("(context.applicationContext as ProtonSyncApp).syncDatabase.calendarEventSyncDao().getByProtonId(accountName, protonEventId) }?.androidEventId == androidEventId")
        val made = clear.indexOf("val values = EventExpansion.contentValues(EventConflictGuard.droppedEdit(syncId, status, protonEventId, mapped))")
        assertTrue(clear, mapped in read until made)
        val written = clear.indexOf("context.contentResolver.update(uri, values, null, null)")
        // Inside the try, so a row that cannot be read keeps its flag.
        assertTrue(clear, clear.indexOf("try {") in 0 until read && made > read && written > made && clear.indexOf("} catch (e: Exception) {") > written)
        assertEquals("one write", 1, Regex(Regex.escape("contentResolver.update(")).findAll(clear).count())
        assertTrue(body("private fun clearSingleEditSyncId(").contains("putNull(CalendarContract.Events._SYNC_ID) put(CalendarContract.Events.DIRTY, 1)"))
    }

    @Test
    fun `the purge asks for the mappings before it deletes, and deletes nothing it could not ask about`() {
        val purge = body("private fun purgeExdatePlaceholders(")
        val unlinked = purge.indexOf("val (unlinked, unlinkedArgs) = PlaceholderPurge.unlinked(androidCalId, masterProtonId)")
        assertTrue(purge, purge.contains("val uri = SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)"))
        assertTrue(purge, purge.contains("provider.query(uri, arrayOf(CalendarContract.Events._ID), unlinked, unlinkedArgs, null)"))
        val unread = purge.indexOf("?: throw IllegalStateException(")
        val tracked = purge.indexOf("val tracked = trackedRows(account, rows)")
        val selection = purge.indexOf("val (selection, args) = PlaceholderPurge.selection(androidCalId, masterProtonId, keepOwn, tracked)")
        val delete = purge.indexOf("return provider.delete(uri, selection, args)")
        assertTrue(purge, unlinked >= 0 && unread > unlinked && tracked > unread && selection > tracked && delete > selection)
        assertFalse(purge, purge.contains("catch"))
        val names = adapter.substringAfter("private fun trackedRows(").substringBefore("\n    }\n")
        assertTrue(names, names.contains("runBlocking { calendarEventSyncDao.getByAndroidIds(account.name, chunk) }.mapNotNull { it.androidEventId }"))
        assertTrue(body("private fun sweepDuplicateLocalRows(").contains(
            "sweepOrphanPlaceholders(provider, account, rows, mappedIds, toDelete + stacked, seriesAwaited(account, eventMappings, rows), calLogName)"
        ))
        assertTrue(body("private fun sweepOrphanPlaceholders(").contains("OrphanPlaceholders.pick(rows, waiting, mappedIds)"))
    }

    @Test
    fun `an answer given while the upload reads its rows is never half of each`() {
        // The held events first, then the rows: read the other way round, a "Keep Proton's" in between left its row in the run
        // as changed and no longer held, and a cancelled occurrence deleted the event on Proton.
        val read = body("private suspend fun readDirtyRows(")
        val held = read.indexOf("val heldProtonIds = EventConflictGuard.heldIds(context, account.name)")
        assertTrue(read, held in 0 until read.indexOf("queryDirtyEvents(provider, calIds)"))
        assertEquals("read once", 1, Regex(Regex.escape("EventConflictGuard.heldIds(")).findAll(read).count())
        assertTrue(read, read.indexOf("dirtyRows.removeAll { it.androidEventId in heldByAndroidId }") > held)
        // The answer clears the row before it lets the event go, so a run that finds the event free finds the row clean.
        val answer = body("private fun answer(", source("EventConflictReceiver"))
        assertTrue(answer, answer.indexOf("keepProtons(context, accountName, protonEventId, androidEventId)") in
            0 until answer.indexOf("EventConflictGuard.release(context, accountName, protonEventId)"))
    }

    @Test
    fun `nothing else settles a cancelled row of Proton's without its id`() {
        // As Proton has it, or left to the rules before: the id back first, then the flag.
        val plan = body("private fun planCancelledEdit(")
        val settle = plan.substringAfter("CancelledSingleEdits.Action.SETTLE -> {").substringBefore("CancelledSingleEdits.Action.WAIT")
        val back = settle.indexOf("if (known != null && row.syncId.isNullOrBlank()) writeSyncIdBack(provider, account, row.androidEventId, known.protonEventId)")
        assertTrue(settle, back in 0 until settle.indexOf("clearSentEdit("))
        val restore = body("private suspend fun restoreRefused(")
        assertTrue(restore, restore.indexOf("writeSyncIdBack(") in 0 until restore.indexOf("clearCancelledRow("))
        val main = File("src/main/java/me/proton/sync").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") && !it.name.contains("Debug") }.toList()
        // The id leaves a row in two places: before the series' update, the row dirty, and once the event's mapping is gone.
        val taken = main.associate { it.name to Regex(Regex.escape("putNull(CalendarContract.Events._SYNC_ID)")).findAll(it.readText()).count() }.filterValues { it > 0 }
        assertEquals(mapOf("CalendarSyncAdapter.kt" to 2), taken)
        val guest = body("private fun settleEditDeletion(")
        assertTrue(guest, guest.indexOf("calendarEventSyncDao.deleteByProtonId(") in 0 until guest.indexOf("putNull(CalendarContract.Events._SYNC_ID)"))
        // And DIRTY is cleared on event rows by these alone (the download's own write carries the id with it).
        val writers = main.filter { Regex("Events\\.DIRTY, 0\\)|Events\\.DIRTY to 0").containsMatchIn(it.readText()) }.map { it.name }.toSortedSet()
        assertEquals(
            sortedSetOf("CalendarMapper.kt", "CalendarSyncAdapter.kt", "EventConflictGuard.kt", "FullResyncCalendar.kt", "SyncUtils.kt"), writers
        )
    }
}
