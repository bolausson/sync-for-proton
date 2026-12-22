package me.proton.sync.calendar

import android.provider.CalendarContract
import me.proton.sync.api.models.EventNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * This member's own part of an event as the phone and Proton last agreed on it (PersonalBaseline, 2.2.10, the second round's
 * review of the invitation's personal part, F1). A change of a member's reminders or colour on Proton moves only the event's
 * ModifyTime, so the phone kept its old copy and an upload sent it back over Proton's newer one. The record tells a change
 * made on the phone from a stale copy, and lets the download bring Proton's change down.
 */
class PersonalBaselineTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val ALERT = CalendarContract.Reminders.METHOD_ALERT
        const val EMAIL = CalendarContract.Reminders.METHOD_EMAIL
        const val PURPLE = "#8080FF"
        const val FERN = "#3CBB3A"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }
    private val fifteen = listOf(EventNotification(type = 1, trigger = "-PT15M"))
    private val oneDay = listOf(EventNotification(type = 1, trigger = "-P1D"))
    private val oneHour = listOf(EventNotification(type = 1, trigger = "-PT1H"))
    private val phone15 = PersonalBaseline.State(PersonalBaseline.remindersText(listOf(15 to ALERT)), null)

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
    fun `the phone's rows and Proton's reminders read the same when the download wrote one from the other`() {
        // Type 0 is an email, any other method an alert, as the upload sends them; order and repeats do not count.
        assertEquals(
            PersonalBaseline.remindersText(listOf(60 to EMAIL, 15 to ALERT, 15 to CalendarContract.Reminders.METHOD_DEFAULT)),
            PersonalBaseline.remindersText(listOf(EventNotification(1, "-PT15M"), EventNotification(0, "-PT1H")))
        )
        // An all-day reminder at noon on the day is -720 minutes on the phone, PT12H on Proton.
        assertEquals(PersonalBaseline.remindersText(listOf(-720 to ALERT)), PersonalBaseline.remindersText(listOf(EventNotification(1, "PT12H"))))
        // A trigger the download cannot convert is left out, as the download leaves it out.
        assertEquals("", PersonalBaseline.remindersText(listOf(EventNotification(1, "garbage"))))
        assertEquals("", PersonalBaseline.remindersText(emptyList<Pair<Int, Int>>()))
        // The colour as the upload sends it: the nearest of Proton's 20, the same from the row's int and from Proton's hex.
        assertEquals(PURPLE, PersonalBaseline.colorOf(0xFF8080FF.toInt()))
        assertEquals(PURPLE, PersonalBaseline.colorOf(PURPLE))
        assertEquals(PURPLE, PersonalBaseline.colorOf("8080ff"))
        assertEquals(PURPLE, PersonalBaseline.colorOf("#FF8080FF"))
        assertNull(PersonalBaseline.colorOf(null as Int?))
        assertNull(PersonalBaseline.colorOf(null as String?))
        assertNull(PersonalBaseline.colorOf("blue"))
        assertEquals(PersonalBaseline.State("1:15", PURPLE), PersonalBaseline.state(listOf(15 to ALERT), 0xFF8080FF.toInt()))
    }

    @Test
    fun `a change made on the phone counts, a colour gone from the row does not, and nothing counts without a record`() {
        val record = PersonalBaseline.encode(PersonalBaseline.State("1:15", PURPLE), inherits = true)
        assertFalse(PersonalBaseline.remindersEdited(record, PersonalBaseline.State("1:15", PURPLE)))
        assertTrue(PersonalBaseline.remindersEdited(record, PersonalBaseline.State("", PURPLE)))
        assertTrue(PersonalBaseline.colorEdited(record, PersonalBaseline.State("1:15", FERN)))
        // Calendar apps drop the colour column on some edits: never a change, so Proton's is never cleared for it.
        assertFalse(PersonalBaseline.colorEdited(record, PersonalBaseline.State("1:15", null)))
        // Not known (rows synced before 2.2.10): nothing counts, so an invitation's answer goes alone.
        assertFalse(PersonalBaseline.remindersEdited(null, PersonalBaseline.State("", FERN)))
        assertFalse(PersonalBaseline.colorEdited(null, PersonalBaseline.State("", FERN)))
        // Not saved (an organiser's personal part Proton did not take): the phone's reminders always count as its own.
        assertTrue(PersonalBaseline.remindersEdited(PersonalBaseline.UNSAVED, PersonalBaseline.State("1:15", null)))
        assertTrue(PersonalBaseline.remindersEdited(PersonalBaseline.UNSAVED, PersonalBaseline.State("", null)))
    }

    @Test
    fun `reminders still the defaults last synced go up as the defaults, and the backfill never fills what the phone removed`() {
        val inheriting = PersonalBaseline.encode(phone15, inherits = true)
        assertTrue(PersonalBaseline.keepsInheriting(inheriting, phone15))
        // The user changed them on the phone, or Proton had a list of its own: sent as the phone has them, as before.
        assertFalse(PersonalBaseline.keepsInheriting(inheriting, PersonalBaseline.State("1:30", null)))
        assertFalse(PersonalBaseline.keepsInheriting(PersonalBaseline.encode(phone15, inherits = false), phone15))
        assertFalse(PersonalBaseline.keepsInheriting(null, phone15))
        assertFalse(PersonalBaseline.keepsInheriting(PersonalBaseline.UNSAVED, phone15))
        // The backfill: only a row that had no reminders at the last sync, or one without a record.
        assertTrue(PersonalBaseline.allowsBackfill(null))
        assertTrue(PersonalBaseline.allowsBackfill(PersonalBaseline.encode(PersonalBaseline.State("", null), inherits = true)))
        assertFalse(PersonalBaseline.allowsBackfill(inheriting))
        assertFalse(PersonalBaseline.allowsBackfill(PersonalBaseline.UNSAVED))
        // After it: the reminders written, the colour as it was.
        val none = PersonalBaseline.encode(PersonalBaseline.State("", PURPLE), inherits = true)
        assertEquals(PersonalBaseline.encode(PersonalBaseline.State("1:15", PURPLE), inherits = true), PersonalBaseline.afterBackfill(none, fifteen, true))
    }

    @Test
    fun `the record after a personal part went up, and the first record of a row synced before 2_2_10`() {
        val before = PersonalBaseline.encode(phone15, inherits = true)
        val phone = PersonalBaseline.State("1:30", FERN)
        assertEquals(PersonalBaseline.encode(phone, inherits = false), PersonalBaseline.afterPush(before, phone, listOf(EventNotification(1, "-PT30M")), saved = true, organiser = false))
        assertEquals(PersonalBaseline.encode(phone, inherits = true), PersonalBaseline.afterPush(before, phone, null, saved = true, organiser = true))
        // Not taken: an organiser's update may have reset Proton's part, so the phone's is the user's until it goes up.
        assertEquals(PersonalBaseline.UNSAVED, PersonalBaseline.afterPush(before, phone, null, saved = false, organiser = true))
        // An invitation's keeps the old record, from which its next upload tells the change again.
        assertEquals(before, PersonalBaseline.afterPush(before, phone, null, saved = false, organiser = false))
        // The first record counts the rows as the inherited defaults only when they are exactly what Proton's amount to.
        assertEquals(PersonalBaseline.encode(phone15, true), PersonalBaseline.firstRecord(phone15, fifteen, inherits = true, invitation = false, null, true))
        assertEquals(PersonalBaseline.encode(phone15, false), PersonalBaseline.firstRecord(phone15, oneDay, inherits = true, invitation = false, null, true))
        assertEquals(PersonalBaseline.encode(phone15, false), PersonalBaseline.firstRecord(phone15, null, inherits = true, invitation = false, null, true))
        assertEquals(PersonalBaseline.encode(phone15, false), PersonalBaseline.firstRecord(phone15, fifteen, inherits = false, invitation = false, null, true))
        // An invitation whose reminders are Proton's gets the same record as any event; so does one without any on either side.
        assertEquals(PersonalBaseline.encode(phone15, true), PersonalBaseline.firstRecord(phone15, fifteen, inherits = true, invitation = true, fifteen, true))
        assertEquals(PersonalBaseline.encode(phone15, false), PersonalBaseline.firstRecord(phone15, fifteen, inherits = false, invitation = true, fifteen, true))
        val none = PersonalBaseline.State("", null)
        assertEquals(PersonalBaseline.encode(none, false), PersonalBaseline.firstRecord(none, null, inherits = true, invitation = true, null, true))
        assertTrue(PersonalBaseline.inheritsAfterDownload(null, cleared = false))
        assertFalse(PersonalBaseline.inheritsAfterDownload(null, cleared = true))
        assertFalse(PersonalBaseline.inheritsAfterDownload(emptyList(), cleared = false))
    }

    @Test
    fun `the review's scenario - a reminder changed on Proton web comes down, and the phone's own change never goes`() {
        // The invitation came down with the calendar's 15-minute defaults; then '1 day before' was set on Proton web.
        val record = PersonalBaseline.encode(phone15, inherits = true)
        val refresh = PersonalBaseline.refresh(record, phone15, oneDay, null, inherits = false)
        assertNotNull(refresh)
        assertEquals(oneDay, refresh!!.reminders)
        assertNull(refresh.color)
        assertEquals(PersonalBaseline.encode(PersonalBaseline.State("1:1440", null), inherits = false), refresh.baseline)
        // A colour set on Proton comes down too; none on Proton never clears the row's.
        assertEquals(FERN, PersonalBaseline.refresh(record, phone15, fifteen, FERN, inherits = true)!!.color)
        assertNull(PersonalBaseline.refresh(record, PersonalBaseline.State("1:15", PURPLE), fifteen, null, inherits = true)!!.color)
        // Nothing differs: nothing is written, the record stays.
        val same = PersonalBaseline.refresh(record, phone15, fifteen, null, inherits = true)!!
        assertNull(same.reminders)
        assertNull(same.color)
        assertEquals(record, same.baseline)
        // An empty list on Proton removes the rows; reminders that are not known (null) leave them alone.
        assertEquals(emptyList<EventNotification>(), PersonalBaseline.refresh(record, phone15, emptyList(), null, inherits = false)!!.reminders)
        assertNull(PersonalBaseline.refresh(record, phone15, null, null, inherits = true)!!.reminders)
        // A list none of whose triggers converts is left alone, as the download leaves it.
        assertNull(PersonalBaseline.refresh(record, phone15, listOf(EventNotification(1, "garbage")), null, inherits = false)!!.reminders)
    }

    @Test
    fun `a reminder of the guest's own that 2_2_9 never sent stays, whoever answers since (review finding K1-1)`() {
        // An invitation in a calendar whose default is 15 minutes; under 2.2.9 the user set "1 day before" on the phone, which
        // that version did not send. The first sync after the update finds the event unchanged and records the row.
        val own = PersonalBaseline.State(PersonalBaseline.remindersText(listOf(1440 to ALERT)), null)
        val first = PersonalBaseline.firstRecord(own, fifteen, inherits = true, invitation = true, defaults = fifteen, defaultsKnown = true)
        // A guest answers, which moves the event's ModifyTime and nothing else: the reminder was replaced by the default then.
        val answered = PersonalBaseline.refresh(first, own, fifteen, protonColor = null, inherits = true)
        assertNull("the user's own reminder is written over", answered?.reminders)
        // Nor at the next answer, by the record the first left, nor when the calendar's default changes.
        val record = answered?.baseline ?: first
        assertNull(PersonalBaseline.refresh(record, own, fifteen, null, inherits = true)?.reminders)
        assertFalse(PersonalBaseline.defaultsMoved(record, oneHour, inherits = true))
        assertNull(PersonalBaseline.refresh(record, own, oneHour, null, inherits = true)?.reminders)
        // It is no change made since the last sync, so an answer goes up without it, as through 2.2.9: Proton's may be newer.
        assertFalse(PersonalBaseline.remindersEdited(record, own))
        // Reminders the user then sets for it on Proton are newer, and come down; from there on both agree.
        val set = PersonalBaseline.refresh(record, own, oneHour, null, inherits = false)!!
        assertEquals(oneHour, set.reminders)
        val agreed = PersonalBaseline.State(PersonalBaseline.remindersText(oneHour), null)
        assertEquals(PersonalBaseline.encode(agreed, inherits = false), set.baseline)
        assertEquals(fifteen, PersonalBaseline.refresh(set.baseline, agreed, fifteen, null, inherits = true)?.reminders)
        // One changed on the phone since is a change, and goes up with the next upload.
        assertTrue(PersonalBaseline.remindersEdited(record, phone15))
    }

    @Test
    fun `a reminder set in Proton web reaches an invitation that only has the calendar's default (review finding CAL-UPG-1)`() {
        fun first(phone: PersonalBaseline.State, protons: List<EventNotification>?, inherits: Boolean, defaults: List<EventNotification>?, known: Boolean = true) =
            PersonalBaseline.firstRecord(phone, protons, inherits, invitation = true, defaults = defaults, defaultsKnown = known)
        // The app wrote the default, 15 minutes; in Proton web the user set "1 day before", before the update or as the very change
        // that brings the first record. Taken for the user's own, the phone's 15 minutes stayed for good.
        val record = first(phone15, oneDay, inherits = false, defaults = fifteen)
        assertEquals(PersonalBaseline.encode(phone15, inherits = false), record)
        assertEquals(oneDay, PersonalBaseline.refresh(record, phone15, oneDay, null, inherits = false)?.reminders)
        // In a calendar without defaults, an invitation without reminders is as the app wrote it too.
        val none = PersonalBaseline.State("", null)
        assertEquals(oneDay, PersonalBaseline.refresh(first(none, oneDay, false, defaults = null), none, oneDay, null, inherits = false)?.reminders)
        // Set by the user on both sides: nothing tells which is the newer one, and each stays where it is.
        val hour = PersonalBaseline.State(PersonalBaseline.remindersText(oneHour), null)
        assertNull(PersonalBaseline.refresh(first(hour, oneDay, false, defaults = fifteen), hour, oneDay, null, inherits = false)?.reminders)
        // The calendar's defaults could not be read this time: nothing tells the app's reminder from the user's, so no record yet.
        assertNull(first(phone15, null, inherits = true, defaults = null, known = false))
        assertNull(first(phone15, oneDay, inherits = false, defaults = null, known = false))
        // The user's own events do not ask for them.
        assertEquals(
            PersonalBaseline.encode(phone15, inherits = false),
            PersonalBaseline.firstRecord(phone15, null, inherits = true, invitation = false, defaults = null, defaultsKnown = false)
        )
    }

    @Test
    fun `a reminder set in Proton web comes with the first look at the invitation, and one of the user's own is never removed by it (second check, CAL-D-1)`() {
        fun look(phone: PersonalBaseline.State, protons: List<EventNotification>?, inherits: Boolean, invitation: Boolean = true, known: Boolean = true) =
            PersonalBaseline.firstLook(phone, protons, inherits, invitation, defaults = fifteen, defaultsKnown = known)
        // The phone has the default the app wrote, web "1 day before". The first look counts the event's change as seen, so left
        // for the next one, the reminder came only once the event changed again: an invitation nobody touches any more never got it.
        val first = look(phone15, oneDay, inherits = false)
        assertEquals(oneDay, first.refresh?.reminders)
        assertNull("no colour is written", first.refresh?.color)
        val now = PersonalBaseline.State(PersonalBaseline.remindersText(oneDay), null)
        assertEquals(PersonalBaseline.encode(now, inherits = false), first.record)
        assertNull("in step from then on", PersonalBaseline.refresh(first.record, now, oneDay, null, inherits = false)?.reminders)
        // Proton holds no reminder at all, as for an invitation from another Proton account: the app never wrote one there, so the
        // 15 minutes on the phone are the user's own, though they are what the default says. They stay, now and at later changes.
        val none = look(phone15, emptyList(), inherits = false)
        assertNull(none.refresh)
        assertNull(PersonalBaseline.refresh(none.record, phone15, emptyList(), null, inherits = false)?.reminders)
        // A list set in web later comes down.
        assertEquals(oneDay, PersonalBaseline.refresh(none.record, phone15, oneDay, null, inherits = false)?.reminders)
        // Reminders of the user's own beside a list of Proton's stay, and so does everything while the two agree or nothing is known.
        assertNull(look(PersonalBaseline.State(PersonalBaseline.remindersText(oneHour), null), oneDay, inherits = false).refresh)
        assertNull(look(phone15, fifteen, inherits = true).refresh)
        assertNull(look(phone15, oneDay, inherits = false, known = false).refresh)
        // The user's own events: Proton's come down with the event's next change, as before.
        assertNull(look(phone15, oneDay, inherits = false, invitation = false).refresh)
    }

    @Test
    fun `a colour that goes up alone leaves the reminders' record as it is (review finding CAL-UPG-2)`() {
        val own = PersonalBaseline.State(PersonalBaseline.remindersText(listOf(1440 to ALERT)), null)
        val record = PersonalBaseline.firstRecord(own, fifteen, inherits = true, invitation = true, defaults = fifteen, defaultsKnown = true)!!
        // The user gives the invitation a colour on the phone: it goes up with Proton's own reminders, the defaults (null).
        val coloured = PersonalBaseline.State(own.reminders, FERN)
        val after = PersonalBaseline.afterPush(record, coloured, sent = null, saved = true, organiser = false, remindersFromPhone = false)
        assertFalse(PersonalBaseline.colorEdited(after, coloured))
        // Recorded as agreed, "1 day before" gave way to the default at the next sync.
        assertFalse(PersonalBaseline.defaultsMoved(after, fifteen, inherits = true))
        assertNull(PersonalBaseline.refresh(after, coloured, fifteen, FERN, inherits = true)?.reminders)
        // Reminders of the phone's that went up are what both have.
        assertEquals(PersonalBaseline.encode(own, inherits = false), PersonalBaseline.afterPush(record, own, oneDay, saved = true, organiser = false))
    }

    @Test
    fun `each part comes down only while the phone has not changed it, and nothing without a record`() {
        val record = PersonalBaseline.encode(PersonalBaseline.State("1:15", PURPLE), inherits = true)
        // The phone changed the reminders: they stay, Proton's colour comes down, the record keeps the old reminders.
        val reminders = PersonalBaseline.refresh(record, PersonalBaseline.State("1:30", PURPLE), oneDay, FERN, inherits = false)!!
        assertNull(reminders.reminders)
        assertEquals(FERN, reminders.color)
        assertEquals(PersonalBaseline.encode(PersonalBaseline.State("1:15", FERN), inherits = true), reminders.baseline)
        assertTrue(PersonalBaseline.remindersEdited(reminders.baseline, PersonalBaseline.State("1:30", FERN)))
        // The phone changed the colour: it stays, Proton's reminders come down.
        val color = PersonalBaseline.refresh(record, PersonalBaseline.State("1:15", FERN), oneDay, "#EC3E7C", inherits = false)!!
        assertEquals(oneDay, color.reminders)
        assertNull(color.color)
        assertTrue(PersonalBaseline.colorEdited(color.baseline, PersonalBaseline.State("1:1440", FERN)))
        // Both changed, no record, a record not saved, or the row not readable: nothing to learn.
        assertNull(PersonalBaseline.refresh(record, PersonalBaseline.State("1:30", FERN), oneDay, PURPLE, inherits = false))
        assertNull(PersonalBaseline.refresh(null, phone15, oneDay, FERN, inherits = false))
        assertNull(PersonalBaseline.refresh(PersonalBaseline.UNSAVED, phone15, oneDay, FERN, inherits = false))
        assertNull(PersonalBaseline.refresh(record, null, oneDay, FERN, inherits = false))
    }

    @Test
    fun `new calendar defaults reach an event that inherits them, never one with a list of its own`() {
        val record = PersonalBaseline.encode(phone15, inherits = true)
        assertTrue(PersonalBaseline.defaultsMoved(record, oneDay, inherits = true))
        assertFalse(PersonalBaseline.defaultsMoved(record, fifteen, inherits = true))
        // Not inheriting now or then, defaults not known or none, no record or not saved: nothing to look at.
        assertFalse(PersonalBaseline.defaultsMoved(record, oneDay, inherits = false))
        assertFalse(PersonalBaseline.defaultsMoved(PersonalBaseline.encode(phone15, inherits = false), oneDay, inherits = true))
        assertFalse(PersonalBaseline.defaultsMoved(record, null, inherits = true))
        assertFalse(PersonalBaseline.defaultsMoved(record, listOf(EventNotification(1, "garbage")), inherits = true))
        assertFalse(PersonalBaseline.defaultsMoved(null, oneDay, inherits = true))
        assertFalse(PersonalBaseline.defaultsMoved(PersonalBaseline.UNSAVED, oneDay, inherits = true))
        // The refresh then writes them.
        assertEquals(oneDay, PersonalBaseline.refresh(record, phone15, oneDay, null, inherits = true)!!.reminders)
    }

    @Test
    fun `only Proton's Type 0 calendars are recorded, and the debug line names no value`() {
        assertTrue(PersonalBaseline.recorded(0))
        assertFalse(PersonalBaseline.recorded(1))
        assertFalse(PersonalBaseline.recorded(2))
        val record = PersonalBaseline.encode(PersonalBaseline.State("0:60,1:15", PURPLE), inherits = true)
        for (line in listOf(
            PersonalBaseline.describe(record, PersonalBaseline.State("0:60,1:15", PURPLE)),
            PersonalBaseline.describe(record, PersonalBaseline.State("", FERN)),
            PersonalBaseline.describe(record, null),
            PersonalBaseline.describe(null, null),
            PersonalBaseline.describe(PersonalBaseline.UNSAVED, null)
        )) {
            // Never a recorded value: no colour, no reminder minutes, no record text.
            assertFalse(line, line.contains("#") || line.contains("0:60") || line.contains("1:15") || line.contains("|"))
        }
        assertNotEquals(PersonalBaseline.describe(record, phone15), PersonalBaseline.describe(record, PersonalBaseline.State("0:60,1:15", PURPLE)))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `every download write, update, create and invitation records it, and a reset row keeps the one before`() {
        val fetched = body("private fun buildFetchedMapping(")
        assertTrue(fetched, fetched.contains("personalBaseline = personalBaselineAfterWrite(provider, calInfo, event, androidEventId, existing)"))
        val after = body("private fun personalBaselineAfterWrite(")
        assertTrue(after, after.contains("if (!PersonalBaseline.recorded(calInfo.type)) return null"))
        // A row left dirty kept the phone's pending part: its record stays until the upload.
        assertTrue(after, after.contains("if (read.dirty) return existing?.personalBaseline"))
        assertTrue(body("private fun buildUpdatedMapping(").contains(
            "personalBaseline = PersonalBaseline.afterPush( existingMapping.personalBaseline, parts.personalState, parts.apiNotifications, personalSaved, organiser = true )"
        ))
        assertTrue(body("private fun buildCreatedMapping(").contains(
            "personalBaseline = PersonalBaseline.afterPush(null, parts.personalState, parts.apiNotifications, saved = true, organiser = true)"
        ))
        // An organiser's personal part, recorded right after it went, whatever the update then did.
        assertTrue(body("private fun settlePushedPersonalPart(").contains(
            "PersonalBaseline.afterPush(mapping.personalBaseline, parts.personalState, parts.apiNotifications, saved, organiser = true)"
        ))
        assertTrue(body("private fun settleInviteePersonalPart(").contains(
            "PersonalBaseline.afterPush( mapping.personalBaseline, parts.personalState, push.notifications, saved, organiser = false, " +
                "remindersFromPhone = push.remindersFromPhone )"
        ))
        assertTrue(body("private fun stampsUnchangedReset(").contains("personalBaseline = existing.personalBaseline"))
        assertTrue(body("private fun buildIcalParts(").contains("personalState = personalState"))
        // The mapping whole since round 9 (its RECURRENCE-ID too), which buildIcalParts reads the baseline from.
        assertTrue(body("private suspend fun uploadModifiedEvent(").contains(
            "existingMapping, timeEditsOf(row, existingMapping) )"
        ))
        assertTrue(body("private fun buildIcalParts(").contains("val personalBaseline = mapping?.personalBaseline"))
    }

    @Test
    fun `the unchanged download records, refreshes on a moved ModifyTime or new defaults, and guards the backfill`() {
        val unchanged = body("private fun finishUnchangedEvent(")
        assertTrue(unchanged, unchanged.contains(
            "needsReminderBackfill(localId, eventIdsWithReminders, locallyDirtyIds) && PersonalBaseline.allowsBackfill(personal)"
        ))
        assertTrue(unchanged, unchanged.contains(
            "settleUnchangedPersonalPart(provider, account, calInfo, existing, event, toBackfill, personal, locallyDirtyIds, calendarSettings)"
        ))
        val settle = body("private fun settleUnchangedPersonalPart(")
        assertTrue(settle, settle.contains("if (read != null && !read.dirty) { val look = PersonalBaseline.firstLook( " +
            "read.state, protonReminders, inherits, invitation = event.isOrganizer == 0, " +
            "defaults = defaultNotificationsFor(calendarSettings, event.fullDay == 1), defaultsKnown = calendarSettings != null ) " +
            "look.refresh?.let { writePersonalRefresh(provider, account, localId, event.id, it) } record = look.record }"))
        assertTrue(settle, settle.contains(
            "(existing.cachedModifyTime != null && event.modifyTime > 0 && event.modifyTime != existing.cachedModifyTime) || " +
                "PersonalBaseline.defaultsMoved(baseline, protonReminders, inherits)"
        ))
        assertTrue(settle, settle.contains(
            "PersonalBaseline.refresh(baseline, readPersonalState(provider, localId)?.state, protonReminders, event.color, inherits)"
        ))
        // The ModifyTime it compares is the one before this run's, recorded after it.
        assertTrue(unchanged, unchanged.indexOf("settleUnchangedPersonalPart(") < unchanged.indexOf("calendarEventSyncDao.setModifyTime("))
        // A changed event's download over a pending personal edit takes Proton's part the phone did not change.
        val write = body("private fun writeFetchedEventRows(")
        assertTrue(write, write.contains(
            "if (preserveLocalDirty && effectiveExistingId != null && existing != null) { " +
                "refreshPendingPersonalPart(provider, account, calInfo, effectiveExistingId, existing, event, protonReminders) }"
        ))
        assertTrue(write, write.indexOf("val results = applyToRow(provider, ops, effectiveExistingId)") in 0 until write.indexOf("refreshPendingPersonalPart("))
        // Written as a sync adapter, so a pending edit keeps its dirty flag.
        val written = body("private fun writePersonalRefresh(")
        assertTrue(written, written.contains("SyncUtils.asCallerSyncAdapter(CalendarContract.Reminders.CONTENT_URI, account)"))
        assertTrue(written, written.contains("SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)"))
        for (f in listOf("settleUnchangedPersonalPart", "refreshPendingPersonalPart", "writePersonalRefresh", "personalBaselineAfterWrite", "readPersonalState")) {
            assertFalse(f, adapter.contains("suspend fun $f("))
        }
    }

    @Test
    fun `an organiser's reminders still the inherited defaults go up as the defaults`() {
        val parts = body("private fun buildIcalParts(")
        assertTrue(parts, parts.contains("val inherits = PersonalBaseline.keepsInheriting(personalBaseline, personalState)"))
        assertTrue(parts, parts.contains(
            "val apiNotifications: List<EventNotification>? = when { inherits || sameNotifications(localNotifications, eventDefaults) -> null " +
                "else -> localNotifications }"
        ))
    }
}
