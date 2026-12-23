package me.proton.sync.calendar

import me.proton.sync.api.models.EventNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Removing every reminder from an event sticks (ClearedReminders, B-035, 2.2.10). Proton's events feed was measured
 * reporting `Notifications: null` for an event the app had sent an empty list for, which reads as "the calendar's
 * defaults", and the download put them back. The event's mapping now keeps a mark while Proton says null.
 */
class ClearedRemindersTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }
    private val defaults = listOf(EventNotification(type = 1, trigger = "-PT15M"))
    private val own = listOf(EventNotification(type = 0, trigger = "-PT1H"))

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    @Test
    fun `the download writes Proton's own list, none while the mark is set, and the defaults otherwise`() {
        // Proton's own list always wins, an empty one included: it says "no reminders" by itself.
        assertEquals(own, ClearedReminders.effective(own, cleared = true, defaults = defaults))
        assertEquals(emptyList<EventNotification>(), ClearedReminders.effective(emptyList(), cleared = false, defaults = defaults))
        // Null is "the calendar's defaults", unless this member cleared the event's reminders.
        assertEquals(defaults, ClearedReminders.effective(null, cleared = false, defaults = defaults))
        assertEquals(emptyList<EventNotification>(), ClearedReminders.effective(null, cleared = true, defaults = defaults))
        // Defaults that could not be read stay unknown, as before (B-012): nothing to give.
        assertNull(ClearedReminders.effective(null, cleared = false, defaults = null))
    }

    @Test
    fun `the mark stays only while Proton reports no list of its own`() {
        assertTrue(ClearedReminders.keptAfterDownload(cleared = true, protonList = null))
        assertFalse(ClearedReminders.keptAfterDownload(cleared = true, protonList = own))
        // An empty list says the same as the mark, so a later null means the defaults again, as Proton's clients read it.
        assertFalse(ClearedReminders.keptAfterDownload(cleared = true, protonList = emptyList()))
        assertFalse(ClearedReminders.keptAfterDownload(cleared = false, protonList = null))
    }

    @Test
    fun `an upload Proton took sets the mark for "none" and drops it for anything else, one it did not take changes nothing`() {
        assertTrue(ClearedReminders.afterUpload(before = false, sent = emptyList(), saved = true, settled = true))
        assertFalse(ClearedReminders.afterUpload(before = true, sent = own, saved = true, settled = true))
        // Back on the calendar's defaults (the phone's reminders are the defaults again): null went up.
        assertFalse(ClearedReminders.afterUpload(before = true, sent = null, saved = true, settled = true))
        // Not taken while the row stays dirty for another try: nothing changes.
        assertTrue(ClearedReminders.afterUpload(before = true, sent = own, saved = false, settled = false))
        assertFalse(ClearedReminders.afterUpload(before = false, sent = emptyList(), saved = false, settled = false))
    }

    @Test
    fun `a row settled without its personal part keeps the mark the phone holds (the second round's review, F3)`() {
        // The update reset Proton's reminders to null, the personal part with [] failed, the row was settled and the user
        // told the reminders apply on this phone: the mark is set, so the next backfill does not bring the defaults back.
        assertTrue(ClearedReminders.afterUpload(before = false, sent = emptyList(), saved = false, settled = true))
        assertEquals(emptyList<EventNotification>(), ClearedReminders.effective(null, cleared = true, defaults = defaults))
        // Reminders of the phone's own, or its defaults: no mark.
        assertFalse(ClearedReminders.afterUpload(before = true, sent = own, saved = false, settled = true))
        assertFalse(ClearedReminders.afterUpload(before = true, sent = null, saved = false, settled = true))
    }

    @Test
    fun `the personal part's log line tells the defaults from no reminders, what was sent and what Proton kept`() {
        assertEquals("defaults", ClearedReminders.logForm(null))
        assertEquals("0", ClearedReminders.logForm(emptyList<EventNotification>()))
        assertEquals("1", ClearedReminders.logForm(own))
        val push = body("private suspend fun pushPersonalPart(")
        assertTrue(push, push.contains("sent notifications=\${ClearedReminders.logForm(notifications)}"))
        assertTrue(push, push.contains(
            "val storedNotifications = if (stored?.containsKey(\"Notifications\") == true) { " +
                "ClearedReminders.logForm(stored[\"Notifications\"] as? List<*>) } else \"?\""
        ))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `both download paths read the mark, and an unchanged event drops it once Proton has a list again`() {
        val write = body("private fun writeFetchedEventRows(")
        assertTrue(write, write.contains(
            "val protonReminders = ClearedReminders.effective( event.notifications, existing?.remindersCleared == true, " +
                "defaultNotificationsFor(calendarSettings, event.fullDay == 1) )"
        ))
        assertTrue(write, write.contains("protonNotifications = protonReminders,"))
        val unchanged = body("private fun finishUnchangedEvent(")
        assertTrue(unchanged, unchanged.contains(
            "val toBackfill = ClearedReminders.effective( event.notifications, existing.remindersCleared, " +
                "defaultNotificationsFor(calendarSettings, event.fullDay == 1) )"
        ))
        assertTrue(unchanged, unchanged.contains("settleUnchangedMapping(provider, account, calInfo, existing, event, locallyDirtyIds)"))
        val settle = body("private fun settleUnchangedMapping(")
        assertTrue(settle, settle.contains(
            "if (existing.remindersCleared && !ClearedReminders.keptAfterDownload(true, event.notifications)) { " +
                "runBlocking { calendarEventSyncDao.setRemindersCleared(account.name, existing.protonEventId, false) }"
        ))
        val fetched = body("private fun buildFetchedMapping(")
        assertTrue(fetched, fetched.contains(
            "remindersCleared = ClearedReminders.keptAfterDownload(existing?.remindersCleared == true, event.notifications)"
        ))
        // Both callers hand the mapping over, the repair's stamp too.
        val apply = body("private suspend fun applyFetchedEvents(")
        assertTrue(apply, apply.contains("androidEventId = androidEventId, existing = existing ) )"))
        assertTrue(body("private fun stampsUnchangedReset(").contains("androidEventId = rowId, existing = existing )"))
        assertFalse(adapter.contains("suspend fun settleUnchangedMapping("))
    }

    @Test
    fun `every upload of this member's reminders records the mark, an update, a refused update, a create and an invitation`() {
        val update = body("private suspend fun uploadUpdateEvent(")
        assertTrue(update, update.contains("buildUpdatedMapping( existingMapping = existingMapping, parts = parts, personalSaved = personalSaved,"))
        // The personal part goes first, so the mark follows what Proton took.
        assertTrue(update, update.indexOf("val personalSaved = pushPersonalPart(") < update.indexOf("buildUpdatedMapping("))
        // The row is settled: what Proton took, or what the phone holds when it took nothing (F3).
        assertTrue(body("private fun buildUpdatedMapping(").contains(
            "remindersCleared = ClearedReminders.afterUpload( existingMapping.remindersCleared, parts.remindersAfterPush(personalSaved), personalSaved, settled = true ),"
        ))
        // Recorded right after the push, whatever the update did: refused as an operation or as a request, or thrown.
        val pushed = update.indexOf("settlePushedPersonalPart(account, existingMapping, parts, personalSaved, acknowledged = ")
        assertTrue(update, pushed > update.indexOf("val personalSaved = pushPersonalPart("))
        assertTrue(update, pushed < update.indexOf("val updateResponse = updateResult.getOrThrow()"))
        assertTrue(body("private fun settlePushedPersonalPart(").contains(
            "recordClearedReminders(account, mapping, parts.remindersAfterPush(saved), saved, settled = false)"
        ))
        // A refused operation given up: settled, so the mark follows what the phone holds.
        val settle = body("private fun settleUpdateOpResponse(")
        assertTrue(settle, settle.contains("if (gaveUp) recordClearedReminders(account, existingMapping, parts.remindersAfterPush(personalSaved), personalSaved, settled = true)"))
        assertTrue(settle, settle.indexOf("val gaveUp = handleUploadOpRejection(") < settle.indexOf("if (gaveUp) recordClearedReminders("))
        assertTrue(body("private suspend fun uploadCreateEvent(").contains("carryOver = EventCarryOver.afterCreate(parts.nowStamp, occurrenceParent.carryOver), parts = parts )"))
        assertTrue(body("private fun buildCreatedMapping(").contains(
            "remindersCleared = ClearedReminders.afterUpload(before = false, sent = parts.apiNotifications, saved = true, settled = true)"
        ))
        // An invitation's personal part records it only for the reminders the phone changed.
        assertTrue(body("private fun settleInviteePersonalPart(").contains(
            "if (push.remindersFromPhone) recordClearedReminders(account, mapping, push.notifications, saved, settled)"
        ))
        val record = body("private fun recordClearedReminders(")
        assertTrue(record, record.contains("val cleared = ClearedReminders.afterUpload(mapping.remindersCleared, sent, saved, settled)"))
        assertTrue(record, record.contains("if (cleared == mapping.remindersCleared) return"))
        assertTrue(record, record.contains("calendarEventSyncDao.setRemindersCleared(account.name, mapping.protonEventId, cleared)"))
    }

    @Test
    fun `the upload still sends an empty list for no reminders and null only for the calendar's defaults, as Proton's web`() {
        // Since the second 2.2.10 round also for rows still the inherited defaults as last synced (PersonalBaseline).
        val parts = body("private fun buildIcalParts(")
        assertTrue(parts, parts.contains(
            "val apiNotifications: List<EventNotification>? = when { inherits || ReminderTriggers.same(localNotifications, eventDefaults) -> null " +
                "else -> localNotifications }"
        ))
        assertTrue(parts, parts.contains("val inherits = PersonalBaseline.keepsInheriting(personalBaseline, personalState)"))
    }
}
