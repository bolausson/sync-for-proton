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
    fun `a week reminder an older version could not read comes with the event's next look, and the phone's own stay (B-126)`() {
        val both = listOf(EventNotification(1, "-P1W"), EventNotification(1, "-PT15M"))
        val old = PersonalBaseline.encode(phone15, inherits = false) // as 2.2.10 recorded it: without the week
        assertTrue(PersonalBaseline.missedWeeks(old, both))
        val come = PersonalBaseline.refresh(old, phone15, both, null, inherits = false)!!
        assertEquals(both, come.reminders)
        assertFalse("once", PersonalBaseline.missedWeeks(come.baseline, both))
        // The user has changed the reminders on the phone since: theirs stay.
        val hour = PersonalBaseline.State(PersonalBaseline.remindersText(oneHour), null)
        // An invitation whose reminders 2.2.10 recorded as apart from Proton's, the week left out: still apart.
        val apart = PersonalBaseline.firstRecord(hour, fifteen, inherits = false, invitation = true, defaults = null, defaultsKnown = true)
        assertNull(PersonalBaseline.refresh(apart, hour, both, null, inherits = false, moved = false)?.reminders)
        // The user changed the other reminder before that look: theirs stays, and the week they never saw comes beside it, or
        // the next upload would take it off Proton.
        val merged = PersonalBaseline.refresh(old, hour, both, null, inherits = false, moved = false)!!
        assertEquals(PersonalBaseline.remindersText(listOf(60 to ALERT, 10080 to ALERT)), PersonalBaseline.remindersText(merged.reminders!!))
        assertTrue("still theirs to send", PersonalBaseline.remindersEdited(merged.baseline, PersonalBaseline.State(PersonalBaseline.remindersText(merged.reminders!!), null)))
        assertFalse(PersonalBaseline.missedWeeks(merged.baseline, both))
        // Apart: looked at once, the record names Proton's with the week, so one added there later comes down.
        val seen = PersonalBaseline.refresh(apart, hour, both, null, inherits = false, moved = false)!!
        assertNull(seen.reminders)
        assertTrue(PersonalBaseline.missedWeeks(apart, both) && !PersonalBaseline.missedWeeks(seen.baseline, both))
        val two = both + EventNotification(1, "-P2W")
        assertEquals(two, PersonalBaseline.refresh(seen.baseline, hour, two, null, inherits = false, moved = true)?.reminders)
        for (none in listOf(null, PersonalBaseline.UNSAVED)) assertFalse(PersonalBaseline.missedWeeks(none, both))
        assertFalse(PersonalBaseline.missedWeeks(old, oneDay))
        assertFalse(PersonalBaseline.missedWeeks(old, null))
    }

    @Test
    fun `a week that took the place of the other reminder comes too (review of B-126)`() {
        val week = listOf(EventNotification(1, "-P1W"))
        // 2.2.10 could read none of Proton's reminders, so it kept the 15 minutes and recorded them as agreed.
        val old = PersonalBaseline.encode(phone15, inherits = false)
        assertTrue(PersonalBaseline.missedWeeks(old, week))
        val come = PersonalBaseline.refresh(old, phone15, week, null, inherits = false, moved = false)!!
        assertEquals(week, come.reminders)
        assertFalse("once", PersonalBaseline.missedWeeks(come.baseline, week))
        // Seen already, beside another reminder of before.
        assertFalse(PersonalBaseline.missedWeeks(PersonalBaseline.encode(PersonalBaseline.State("1:10080,1:15", null), false), week))
        // An own event straight from 2.2.9, whose first record is made of the row.
        assertEquals(week, PersonalBaseline.firstLook(phone15, week, inherits = false, invitation = false, defaults = null, defaultsKnown = true).refresh?.reminders)
    }

    @Test
    fun `a week the user added by hand too is not doubled, and an edit that waits does not take one off Proton (review of B-126)`() {
        val both = listOf(EventNotification(1, "-P1W"), EventNotification(1, "-PT15M"))
        val old = PersonalBaseline.encode(phone15, inherits = false)
        val byHand = PersonalBaseline.State(PersonalBaseline.remindersText(listOf(15 to ALERT, 10080 to ALERT)), null)
        val merged = PersonalBaseline.refresh(old, byHand, both, null, inherits = false, moved = false)!!
        assertEquals("nothing to write", null, merged.reminders)
        // Web had put the week in the place of the 15 minutes, which the phone still has beside its own week: the user's list goes up,
        // and is not taken for what Proton has (third review).
        val week = listOf(EventNotification(1, "-P1W"))
        val replaced = PersonalBaseline.refresh(old, byHand, week, null, inherits = false, moved = false)!!
        assertTrue(PersonalBaseline.remindersEdited(replaced.baseline, byHand))
        // The same on the calendar's defaults, set in web to a list of its own meanwhile: not sent as the defaults.
        val defaults = PersonalBaseline.encode(phone15, inherits = true)
        assertFalse(PersonalBaseline.keepsInheriting(PersonalBaseline.refresh(defaults, byHand, both, null, inherits = false, moved = false)!!.baseline, byHand))
        assertFalse(PersonalBaseline.missedWeeks(merged.baseline, both))
        // Without a record (an edit made under 2.2.9), or one the user chose to keep: the phone's reminders with the week.
        val hour = PersonalBaseline.State(PersonalBaseline.remindersText(oneHour), null)
        for (record in listOf(null, old)) {
            assertEquals("1:10080,1:60", PersonalBaseline.remindersText(PersonalBaseline.weeksBeside(record, hour, both)!!))
            assertNull(PersonalBaseline.weeksBeside(record, byHand, both))
            assertNull(PersonalBaseline.weeksBeside(record, hour, fifteen))
            assertNull(PersonalBaseline.weeksBeside(record, hour, null))
        }
        // Not one the phone had and the user took off, nor on an invitation whose reminders are apart, nor after a push that failed.
        assertNull(PersonalBaseline.weeksBeside(PersonalBaseline.encode(byHand, inherits = false), hour, both))
        assertNull(PersonalBaseline.weeksBeside(PersonalBaseline.firstRecord(hour, fifteen, inherits = false, invitation = true, defaults = null, defaultsKnown = true), hour, both))
        assertNull(PersonalBaseline.weeksBeside(PersonalBaseline.UNSAVED, hour, both))
        // Brought once: a week the user takes off again while the edit still waits stays off (third review).
        for (record in listOf(null, old)) assertNull(PersonalBaseline.weeksBeside(PersonalBaseline.withWeeks(record, both, inherits = false), hour, both))
        assertEquals(PersonalBaseline.UNSAVED, PersonalBaseline.withWeeks(null, both, inherits = false))
        assertTrue(PersonalBaseline.remindersEdited(PersonalBaseline.withWeeks(old, both, inherits = false), hour))
        val brings = body("private fun bringMissedWeeks(")
        assertTrue(brings, brings.contains("calendarEventSyncDao.setPersonalBaseline(account.name, eventId, PersonalBaseline.withWeeks(baseline, protonReminders, inherits))"))
        assertTrue(brings, brings.contains("writePersonalRefresh(provider, account, androidEventId, eventId, PersonalBaseline.Refresh(list, null, baseline.orEmpty()))"))
        // Where it is asked: an unchanged event whose edit waits, one the download writes over such an edit, and "Keep mine".
        val settle = body("private fun settleUnchangedPersonalPart(")
        assertTrue(settle, settle.contains("} else if (event.isOrganizer != 0) { bringMissedWeeks(provider, account, localId, event.id, null, protonReminders, inherits) }"))
        val pending = body("private fun refreshPendingPersonalPart(")
        // A reset by an update without an answer is not taken for the user's choice (review of 2.2.12).
        assertTrue(pending, pending.indexOf("val reset = existing.updateSent != null && event.notifications == null") in 0 until pending.indexOf("PersonalBaseline.refresh("))
        // The reminders alone: with the colour left out too, web's gave way to the phone's older one (full review of 2.2.12).
        assertTrue(pending, pending.contains("protonReminders.takeUnless { reset }, event.color, inherits, moved = false)"))
        assertTrue(pending, pending.contains("if (reset) existing.personalBaseline?.let { PersonalBaseline.inherits(it) } == true"))
        assertTrue(pending, pending.contains("if (!reset && existing.personalBaseline == null && event.isOrganizer != 0) bringMissedWeeks(provider, account, androidEventId, event.id, null, protonReminders, inherits)"))
        assertTrue(pending, pending.contains("event.color, inherits, moved = false)"))
        assertTrue(pending, pending.contains("calendarEventSyncDao.setPersonalBaseline(account.name, event.id, it.baseline)"))
        val apply = body("private suspend fun applyFetchedEvents(")
        assertTrue(apply, apply.contains("if (collision == LocalCollision.SKIP_EVENT) { bringWeeksToKeptVersion(provider, account, event, existing, calendarSettings) continue }"))
        val kept = body("private fun bringWeeksToKeptVersion(")
        assertTrue(kept, kept.contains("if (existing != null && EventConflictGuard.isLocalWins(context, account.name, event.id)) bringWeeksToWaitingRow(provider, account, event, existing, settings)"))
        val waiting = body("private fun bringWeeksToWaitingRow(")
        // One the repair reset goes up as it is too.
        assertTrue(body("private fun stampsUnchangedReset(").contains("calendarEventSyncDao.upsert(stamped) } bringWeeksToWaitingRow(provider, account, event, existing, ctx.calendarSettings)"))
        assertTrue(waiting, waiting.contains("bringMissedWeeks( provider, account, row, event.id, existing.personalBaseline, protons, PersonalBaseline.inheritsAfterDownload("))
        assertTrue(waiting, waiting.contains("if (event.isOrganizer == 0) return"))
    }

    @Test
    fun `an update straight from 2-2-9 or older makes the first record right with a week in it, and the week comes at once`() {
        val both = listOf(EventNotification(1, "-P1W"), EventNotification(1, "-PT15M"))
        fun look(phone: PersonalBaseline.State, protons: List<EventNotification>?, inherits: Boolean, invitation: Boolean, defaults: List<EventNotification>?) =
            PersonalBaseline.firstLook(phone, protons, inherits, invitation, defaults, defaultsKnown = true)
        val now = PersonalBaseline.State(PersonalBaseline.remindersText(both), null)
        // An own event with the calendar's defaults of a week and 15 minutes: the phone has the 15 minutes.
        val own = look(phone15, both, inherits = true, invitation = false, defaults = both)
        assertEquals(both, own.refresh?.reminders)
        assertTrue(PersonalBaseline.keepsInheriting(own.record, now))
        // An invitation with that list of its own, and one with a day where the phone has such defaults: both come.
        assertEquals(both, look(phone15, both, inherits = false, invitation = true, defaults = fifteen).refresh?.reminders)
        assertEquals(oneDay, look(phone15, oneDay, inherits = false, invitation = true, defaults = both).refresh?.reminders)
        // An own event whose reminder on the phone is another one: as before, with the event's next change on Proton.
        val hour = PersonalBaseline.State(PersonalBaseline.remindersText(oneHour), null)
        val differs = look(hour, both, inherits = false, invitation = false, defaults = null)
        // But the week it never saw comes beside it, or the phone's next edit would take that off Proton (third review).
        assertEquals("1:10080,1:60", PersonalBaseline.remindersText(differs.refresh!!.reminders!!))
        assertEquals("1:10080,1:60", differs.record!!.substringBefore('|'))
        assertEquals("the next change on Proton comes down", oneDay,
            PersonalBaseline.refresh(differs.record, PersonalBaseline.State("1:10080,1:60", null), oneDay, null, inherits = false)?.reminders)
        assertNull("no week: as before", look(hour, fifteen, inherits = false, invitation = false, defaults = null).refresh)
        assertFalse(PersonalBaseline.missedWeeks(differs.record, both))
    }

    @Test
    fun `the look waits for an event it could not look at, and brings the weeks to a calendar the app only reads (full review)`() {
        val finish = body("private fun finishUnchangedEvent(")
        assertTrue(finish, finish.contains("val lookWaits = (existing.cachedModifyTime ?: 0) < 0 && (settingsRead.failedForNow || PersonalBaseline.recorded(calInfo.type) && record == null && localId in locallyDirtyIds)"))
        assertTrue(finish, finish.contains("existing.cachedModifyTime != event.modifyTime && !lookWaits && runNotes?.isUnsettled(calInfo.id, event.id) != true)"))
        assertTrue(CalendarSettingsRead(null, httpCode = 503).failedForNow && CalendarSettingsRead(null, httpCode = 429).failedForNow && CalendarSettingsRead(null, cause = java.io.IOException()).failedForNow)
        // One that can never be read would have the whole calendar fetched at every sync.
        assertFalse(CalendarSettingsRead(null, httpCode = 403).failedForNow)
        val protons = listOf(EventNotification(1, "-PT15M"), EventNotification(1, "-P1W"))
        assertTrue(PersonalBaseline.lacksOnlyWeeks(phone15, protons))
        val more = PersonalBaseline.State(PersonalBaseline.remindersText(listOf(15 to ALERT, 30 to ALERT)), null)
        assertFalse(PersonalBaseline.lacksOnlyWeeks(more, protons))
        assertFalse(PersonalBaseline.lacksOnlyWeeks(phone15, protons.take(1)))
        assertFalse(PersonalBaseline.lacksOnlyWeeks(null, protons))
        val settle = body("private fun settleUnchangedPersonalPart(")
        assertTrue(settle, settle.contains("if ((existing.cachedModifyTime ?: 0) < 0 && localId !in locallyDirtyIds && PersonalBaseline.lacksOnlyWeeks("))
    }

    @Test
    fun `every event of the user's own calendars is looked at once more after the update`() {
        // An unchanged calendar is skipped and a windowed listing fetches only what moved, so without it the week never came,
        // and an invitation last seen by 2.2.9 never got its first record.
        val sync = body("private suspend fun performCalendarSync(")
        val look = sync.indexOf("lookAtEveryEventOnce(account, calendars)")
        assertTrue(sync, look > sync.indexOf("val calendars = fetchCalendarList(") && look < sync.indexOf("linkSentCreates("))
        val once = body("private suspend fun lookAtEveryEventOnce(")
        // And again once emails to guests are switched on (2.3.4, B-146), in the calendars whose guests are recorded.
        assertTrue(once, once.contains("if (prefs.getBoolean(key, false) && !switchedOn) {"))
        assertTrue(once, once.contains("val looked = if (prefs.getBoolean(key, false)) calendars.filter { it.type == 0 && ownsCalendar(account, it) } else calendars"))
        assertTrue("not ticked off while the addresses cannot be read", once.indexOf("keyManager.getAddressEmails(account.name).isEmpty()) return") in 0 until once.indexOf("putBoolean(guestsKey, guests)"))
        assertTrue(once, once.contains("for (calendar in looked) { calendarEventSyncDao.forgetModifyTimes(account.name, calendar.id) resetCalendarCursor(account, calendar.id) }"))
        assertTrue(body("private fun settleUnchangedPersonalPart(").contains("protonReminders, event.color, inherits, moved && seen > 0)"))
        assertTrue(body("private fun buildIcalParts(").contains("trigger = ReminderTriggers.of(minutes, allDay == 1)"))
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

    @Test
    fun `an invitation's answer stays in the record whatever becomes of its reminders and colour`() {
        val record = PersonalBaseline.withAnswer(PersonalBaseline.encode(phone15, inherits = true), "1,3")
        assertTrue(PersonalBaseline.hasAnswer(record))
        val changed = PersonalBaseline.State("1:30", null)
        fun kept(baseline: String?) = PersonalBaseline.answerIsSynced(baseline, "1,3", PersonalBaseline.State("0:7", null))
        assertTrue(kept(record))
        val thirty = listOf(EventNotification(1, "-PT30M"))
        assertTrue(kept(PersonalBaseline.afterPush(record, changed, thirty, saved = true, organiser = false)))
        assertTrue(kept(PersonalBaseline.afterPush(record, changed, null, saved = true, organiser = false, remindersFromPhone = false)))
        assertTrue(kept(PersonalBaseline.afterPush(record, changed, thirty, saved = false, organiser = false)))
        assertTrue(kept(PersonalBaseline.refresh(record, phone15, thirty, PURPLE, inherits = false)!!.baseline))
        assertTrue(kept(PersonalBaseline.afterBackfill(record!!, thirty, inherits = false)))
        // And the rest of the record reads as before beside it, the reminders apart included.
        assertFalse(PersonalBaseline.remindersEdited(record, phone15))
        assertTrue(PersonalBaseline.keepsInheriting(record, phone15))
        val apart = PersonalBaseline.firstRecord(phone15, thirty, inherits = false, invitation = true, defaults = null, defaultsKnown = true)
        assertNull(PersonalBaseline.refresh(PersonalBaseline.withAnswer(apart, "1"), phone15, thirty, null, inherits = false)!!.reminders)
        assertEquals(apart, PersonalBaseline.withAnswer(PersonalBaseline.withAnswer(apart, "1"), null))
        // Nothing to add it to, and no answer without a row of the account's own.
        assertNull(PersonalBaseline.withAnswer(null, "1"))
        assertEquals(PersonalBaseline.UNSAVED, PersonalBaseline.withAnswer(PersonalBaseline.UNSAVED, "1"))
        assertNull(PersonalBaseline.answerText(emptyList()))
    }

    @Test
    fun `an answer is recorded only where both sides have it, and taken out before the sync writes the guests`() {
        val agreed = body("private fun agreedAnswer(")
        assertTrue(agreed, agreed.contains(".takeIf { stored.status == androidToProtonStatus(answer.second) && CalendarRunNotes.holdsEdit(provider, rowId) == false }"))
        val write = body("private fun writeFetchedEventRows(")
        assertTrue(write, write.indexOf("val recorded = if (existing != null && (!preserveLocalDirty && !deletedRow || answerReplaced)) withoutAnswer(account, existing) else existing") in 0 until write.indexOf("applyToRow("))
        val poll = body("private fun pollGuestStatuses(")
        assertTrue(poll, poll.indexOf("val before = withoutAnswer(account, mapping)") in 0 until poll.indexOf("provider.applyBatch(ops)"))
        val answer = squash(code(adapter.substringAfter("private suspend fun uploadAttendeeRsvp(").substringBefore("private fun inviteePersonalPush(")))
        assertTrue(answer, answer.contains("if (statusResp.isSuccessful) { parts.agreedAnswer = ownAnswerText(row.asRead.guests, allMyEmails)"))
        assertTrue(answer, answer.contains("if (protonStatus == stored?.status) parts.agreedAnswer = "))
        assertTrue(answer, answer.indexOf("settleInviteePersonalPart(") < answer.indexOf("recordAnswer(account, protonEventId, parts.agreedAnswer)"))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `every download write, update, create and invitation records it, and a reset row keeps the one before`() {
        val fetched = body("private fun buildFetchedMapping(")
        assertTrue(fetched, fetched.contains("personalBaseline = personalBaselineAfterWrite(provider, account, calInfo, event, androidEventId, existing)"))
        val after = body("private fun personalBaselineAfterWrite(")
        assertTrue(after, after.contains("if (!PersonalBaseline.recorded(calInfo.type)) return null"))
        // A row left dirty kept the phone's pending part: its record stays until the upload.
        // As the pending part's refresh left it, right before.
        assertTrue(after, after.contains("if (read.dirty) return existing?.let { runBlocking { calendarEventSyncDao.getByProtonId(it.accountName, event.id) }?.personalBaseline ?: it.personalBaseline }"))
        assertTrue(body("private fun buildUpdatedMapping(").contains(
            "personalBaseline = PersonalBaseline.afterPush( existingMapping.personalBaseline, parts.personalState, parts.ownPart.notifications, personalSaved, organiser = true, " +
                "remindersFromPhone = parts.ownPart.remindersFromPhone )"
        ))
        assertTrue(body("private fun buildCreatedMapping(").contains(
            "personalBaseline = PersonalBaseline.afterPush(null, parts.personalState, parts.apiNotifications, saved = true, organiser = true)"
        ))
        // An organiser's personal part, recorded right after it went, whatever the update then did.
        assertTrue(body("private fun settlePushedPersonalPart(").contains(
            "PersonalBaseline.afterPush( mapping.personalBaseline, parts.personalState, parts.ownPart.notifications, saved, organiser = true, " +
                "remindersFromPhone = parts.ownPart.remindersFromPhone )"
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
            "defaults = defaultNotificationsFor(calendarSettings, event.fullDay == 1), defaultsKnown = calendarSettings != null, " +
            "withGuests = event.isOrganizer != 0 && !event.effectiveAttendees.isNullOrEmpty() ) " +
            "look.refresh?.let { writePersonalRefresh(provider, account, localId, event.id, it) } record = look.record }"))
        assertTrue(settle, settle.contains(
            "else if (moved || " +
                "PersonalBaseline.defaultsMoved(baseline, protonReminders, inherits) || PersonalBaseline.missedWeeks(baseline, protonReminders)"
        ))
        assertTrue(settle, settle.contains(
            "PersonalBaseline.refresh(baseline, readPersonalState(provider, localId)?.state, protonReminders, event.color, inherits, moved && seen > 0)"
        ))
        // The one-time look keeps the time, below zero, so another change Proton made since the last sync is seen at it too.
        assertTrue(settle, settle.contains("val seen = existing.cachedModifyTime ?: 0 val moved = seen != 0L && event.modifyTime > 0 && event.modifyTime != kotlin.math.abs(seen)"))
        assertTrue(File("src/main/java/me/proton/sync/db/daos/SyncDaos.kt").readText().contains(
            "SET cached_modify_time = CASE WHEN cached_modify_time IS NULL THEN -1 ELSE -cached_modify_time END WHERE account_name = :accountName AND proton_calendar_id = :calendarId AND (cached_modify_time IS NULL OR cached_modify_time > 0)"
        ))
        // Below zero a listing fetches the event, as without a time.
        assertTrue(listingSaysChanged(0, 1_790_000_000, 0, -1_790_000_000))
        // The ModifyTime it compares is the one before this run's, recorded after it.
        assertTrue(unchanged, unchanged.indexOf("settleUnchangedPersonalPart(") < unchanged.indexOf("calendarEventSyncDao.setModifyTime("))
        // A changed event's download over a pending personal edit takes Proton's part the phone did not change.
        val write = body("private fun writeFetchedEventRows(")
        assertTrue(write, write.contains(
            "if (preserveLocalDirty && effectiveExistingId != null && recorded != null) { " +
                "refreshPendingPersonalPart(provider, account, calInfo, effectiveExistingId, recorded, event, protonReminders) }"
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
            "val apiNotifications: List<EventNotification>? = when { inherits || ReminderTriggers.same(localNotifications, eventDefaults) -> null " +
                "else -> localNotifications }"
        ))
    }

    /** 1.6.25 to 1.10.57 sent an own meeting's reminder before the update that reset it on Proton (2.2.13, B-126). */
    @Test
    fun `the reminder of an own meeting that an older version lost on Proton stays when a guest answers`() {
        fun list(vararg minutes: Int) = minutes.map { EventNotification(type = 1, trigger = "-PT${it}M") }
        val phone = PersonalBaseline.State("1:45", null)
        val defaults = list(15)
        fun record(state: PersonalBaseline.State, proton: List<EventNotification>?, inherits: Boolean, guests: Boolean, known: Boolean = true) =
            PersonalBaseline.firstRecord(state, proton, inherits, invitation = false, defaults = defaults, defaultsKnown = known, withGuests = guests)
        // A guest answers: the event's change on Proton brings the default, and the user's 45 minutes stay.
        val meeting = record(phone, defaults, inherits = true, guests = true)
        assertNull(PersonalBaseline.refresh(meeting, phone, defaults, null, inherits = true)?.reminders)
        // Nor does the phone's next edit send them as a change: neither side's goes to the other until one of them changes.
        assertFalse(PersonalBaseline.remindersEdited(meeting, phone))
        assertEquals(list(60).size, PersonalBaseline.refresh(meeting, phone, list(60), null, inherits = false)?.reminders?.size)
        // Without guests as before, and so where the phone has just the default.
        assertEquals(1, PersonalBaseline.refresh(record(phone, defaults, inherits = true, guests = false), phone, defaults, null, inherits = true)?.reminders?.size)
        val default = PersonalBaseline.State("1:15", null)
        assertEquals(1, PersonalBaseline.refresh(record(default, list(60), inherits = false, guests = true), default, list(60), null, inherits = false)?.reminders?.size)
        // The defaults not read this time: no record is made that takes the user's for the app's.
        assertNull(record(phone, defaults, inherits = true, guests = true, known = false))
    }

    /** A record of 2.2.12 has the answer of the exact addresses alone (the review of 2.2.13). */
    @Test
    fun `a record from before 2_2_13 is read over every spelling of the own address`() {
        val state = PersonalBaseline.state(listOf(15 to CalendarContract.Reminders.METHOD_ALERT), null)
        val other = PersonalBaseline.state(listOf(30 to CalendarContract.Reminders.METHOD_ALERT), null)
        val record = PersonalBaseline.withAnswer(PersonalBaseline.encode(state, inherits = false), "3")
        // The reminder alone was changed: the "Yes" on the other row is an old one, and nothing goes up.
        val reminder = PersonalBaseline.overEverySpelling(record, listOf(3), listOf(1), other)
        assertEquals(false, PersonalBaseline.answerGiven(reminder, "1,3"))
        assertTrue(PersonalBaseline.answerIsSynced(reminder, "1,3", other))
        // "No" on the exact row: given, over the old "Yes".
        val answered = PersonalBaseline.overEverySpelling(record, listOf(2), listOf(1), state)
        assertEquals(true, PersonalBaseline.answerGiven(answered, "1,2"))
        assertEquals(setOf(1, 3), PersonalBaseline.recordedAnswer(answered))
        // Nothing says why it goes up: not known, and it counts as given as before.
        assertNull(PersonalBaseline.answerGiven(PersonalBaseline.overEverySpelling(record, listOf(3), listOf(1), state), "1,3"))
        // No answer recorded at all, as only another spelling was invited: a changed reminder is no answer.
        val none = PersonalBaseline.encode(state, inherits = false)
        assertTrue(PersonalBaseline.answerIsSynced(PersonalBaseline.overEverySpelling(none, listOf(3), listOf(1), other), "1,3", other))
        assertEquals(none, PersonalBaseline.overEverySpelling(none, listOf(2), listOf(1), other))
        // One whose request has not been answered: given here, whatever else is changed before the next try.
        val sending = PersonalBaseline.underWay(none)
        assertEquals(sending, PersonalBaseline.overEverySpelling(sending, listOf(3), listOf(1), other))
        assertFalse(PersonalBaseline.hasAnswer(sending))
        assertNull(PersonalBaseline.recordedAnswer(sending))
        assertFalse(PersonalBaseline.answerIsSynced(sending, "1,3", other))
        assertEquals(none, PersonalBaseline.overEverySpelling(none, listOf(3), listOf(1), state))
        // A record of this version, one row alone, none.
        val whole = PersonalBaseline.withAnswer(record, "1,3")
        assertEquals(whole, PersonalBaseline.overEverySpelling(whole, listOf(3), listOf(1), state))
        assertEquals(record, PersonalBaseline.overEverySpelling(record, listOf(2), emptyList(), state))
        assertNull(PersonalBaseline.overEverySpelling(null, listOf(2), listOf(1), state))
    }
}
