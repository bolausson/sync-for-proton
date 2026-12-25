package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Dates of an invited series kept on the phone alone, once the organiser changes the series (the review of 2.2.13, B-137). */
class KeptDatesTest {

    private fun kept(id: Long = 9, dirty: Boolean = false, syncId: String? = null, instance: Long = 500) =
        OrphanPlaceholders.Row(id, syncId, "series", 1, 1, dirty, originalInstance = instance, keptAs = KeptDates.MARK)

    private fun other(instance: Long, dirty: Boolean = false, status: Int = 1) = OrphanPlaceholders.Row(20, null, "series", 1, status, dirty, originalInstance = instance)

    private fun pick(
        vararg rows: OrphanPlaceholders.Row, series: Set<String> = setOf("series"), awaited: Set<String> = emptySet(), mapped: Set<Long> = emptySet(), lost: Set<Long> = emptySet()
    ) = KeptDates.pick(rows.toList(), series, awaited, mapped, lost)

    @Test
    fun `a kept date stays whatever else the organiser changes of the series`() {
        assertEquals(emptySet<Long>(), pick(kept(), other(700)))
        assertEquals("the series' download is awaited", emptySet<Long>(), pick(kept(), series = emptySet(), awaited = setOf("series")))
        assertEquals("edited since", emptySet<Long>(), pick(kept(dirty = true), series = emptySet(), lost = setOf(9)))
        assertEquals("on Proton after all", emptySet<Long>(), pick(kept(), series = emptySet(), mapped = setOf(9)))
        assertEquals(emptySet<Long>(), pick(kept(syncId = "x"), series = emptySet()))
        assertEquals("another change waits there", emptySet<Long>(), pick(kept(), other(500, dirty = true)))
    }

    @Test
    fun `a kept date goes once the series is not there any more at that time`() {
        assertEquals(setOf(9L), pick(kept(), other(500)))
        assertEquals("deleted there", setOf(9L), pick(kept(), other(500, status = 2)))
        assertEquals(setOf(9L), pick(kept(), lost = setOf(9)))
        assertEquals(setOf(9L), pick(kept(), series = emptySet()))
        // No other row is ever one of these.
        assertEquals(emptySet<Long>(), pick(other(500), series = emptySet(), lost = setOf(20)))
    }

    /** The second review: compared as text, a series that went on longer, or whose rule was only written differently, took the user's "No" along. */
    @Test
    fun `an occurrence is told by the series' rule, not by its text`() {
        val zone = java.time.ZoneId.of("Europe/Berlin")
        fun at(day: Int, hour: Int = 10) = java.time.ZonedDateTime.of(2027, 1, day, hour, 0, 0, 0, zone).toInstant().toEpochMilli()
        fun occurs(rule: String, hour: Int = 10) = SeriesInstants.occurs(at(18), at(4, hour), "Europe/Berlin", false, rule, null)
        for (rule in listOf("FREQ=WEEKLY", "FREQ=WEEKLY;COUNT=20", "FREQ=WEEKLY;UNTIL=20270301T090000Z", "FREQ=WEEKLY;BYDAY=MO,WE", "FREQ=WEEKLY;WKST=SU;INTERVAL=1;BYDAY=MO")) {
            assertEquals(rule, true, occurs(rule))
        }
        assertEquals("moved", false, occurs("FREQ=WEEKLY", hour = 11))
        assertEquals("ends before it", false, occurs("FREQ=WEEKLY;UNTIL=20270111T090000Z"))
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(adapter.contains("val lost = rows.filter { it.keptAs != null && seriesLacks(provider, androidCalId, it) }"))
        val lacks = adapter.substringAfter("private fun seriesLacks(").substringBefore("/**")
        assertTrue(lacks, lacks.contains("SeriesInstants.occurs(instance,") && lacks.contains("== false } == true } catch (e: Exception) { false }"))
        val keptDates = File("src/main/java/me/proton/sync/calendar/KeptDates.kt").readText()
        assertTrue(keptDates.contains("CalendarContract.Events.DIRTY} = 0 AND"))
    }

    @Test
    fun `only a kept date carries the mark, and it is written before the row is settled`() {
        assertTrue(KeptDates.isMark(KeptDates.MARK))
        assertFalse(KeptDates.isMark(GuestExclusions.MARK))
        assertFalse(KeptDates.isMark(null))
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        val keep = adapter.substringAfter("private fun keepGuestsDate(").substringBefore("private fun nameEventsGivenUpBefore(")
        assertTrue(keep, keep.indexOf("KeptDates.mark(provider, account, androidEventId)") in 0 until keep.indexOf("clearSentEdit("))
        val sweep = adapter.substringAfter("private fun sweepDuplicateLocalRows(").substringBefore("private fun sweepKeptDates(")
        assertTrue(sweep, sweep.indexOf("rows.removeAll { it.id in outdated }") in 0 until sweep.indexOf("sweepStackedPlaceholders("))
    }

    /** What the parts tested on their own are called with: taken out, no other test failed (the review of 2.2.13). */
    @Test
    fun `the parts of 2_2_13 are wired into the upload`() {
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        fun between(from: String, to: String) = adapter.substringAfter(from, "").substringBefore(to)
        val answer = between("private suspend fun uploadAttendeeRsvp(", "private fun prepareReply(")
        for (call in listOf(
            "recorded = PersonalBaseline.recordedAnswer(known.personalBaseline)", "mapping.copy(personalBaseline = answerRecord(",
            "} else if (overtaken) {", "runNotes?.awaitsDownload()", "settleLostReply(account, protonEventId, stored)"
        )) assertTrue("$call: $answer", answer.contains(call))
        val kept = between("private fun answerKept(provider: ContentProviderClient,", "private fun ownAnswerRows(")
        assertTrue(kept, kept.contains("val given = PersonalBaseline.answerGiven(record, answer)") && kept.contains("answerRecord(existing.personalBaseline, rows, own, state)"))
        assertTrue(between("private fun ownAnswerRows(", "private fun writeFetchedEventRows(").contains("isOwnAddress(it.first, own)"))
        val decline = between("private suspend fun declineBeforeDeletion(", "private fun queueDecline(")
        val queued = decline.indexOf("queueDecline(account, provider, row, mapping,")
        assertTrue(decline, queued in 0 until decline.indexOf("apiClient.updateAttendeeStatus("))
        assertTrue(decline, decline.contains("InviteReply.afterLostAnswer(reply, mine?.status, mine?.updateTime)") && decline.contains("it.copy(taken = true)"))
        assertTrue(between("private fun givesCopyItsOwnUid(", " fun ").contains("it.isOrganizer != 0"))
        for (call in listOf("seriesExdates.line(", "ICalUtils.untilOfItsKind(", "UploadTimes.endInItsOwnZone(", "guestsAddedInWeb(")) assertTrue(call, adapter.contains(call))
        assertTrue(decline, decline.contains("isTransient(read.code(), code) || !DeletedSeries.waitsOnceMore("))
        for (call in listOf(
            "listOf(protonEventId), EventRetimePlanner.RETIME_TAG) resetCalendarCursor(account, protonCalendarId)",
        )) assertTrue(call, answer.contains(call))
        assertTrue(answer, answer.contains("val known = if (waits) mapping else mapping.copy("))
        assertTrue(between("private fun pollGuestStatuses(", "private fun findLocalEventBySyncId(").contains("it + ownRowsBeside(it, emails, statuses, statusByToken, uids, own)"))
        val times = between("private fun withTimesOf(", "private suspend fun bringMissingEdits(")
        assertTrue(times, times.contains("guestsAddedInWeb(") && times.contains("else newer.copy(guestFingerprint = null)).also { runBlocking { calendarEventSyncDao.upsert(it) } }"))
        assertTrue(adapter.contains("rememberOwedDates(protonEventId, androidEventId, parts, guestPlan.recipients)"))
        val lacksRow = between("private fun seriesLacks(", "/**")
        assertTrue(lacksRow, lacksRow.contains("CalendarContract.Events.DELETED} = 0 AND") && lacksRow.contains("CalendarContract.Events.CALENDAR_ID} = ?"))
        val prepare = between("private fun prepareReply(", "private fun replyTo(")
        assertTrue(prepare, prepare.contains("it.eventId == mapping.protonEventId && (!it.taken || it.status != status)") && prepare.contains("firstOrNull { it.trim().lowercase() !in own }"))
        assertTrue(adapter.contains("val outdated = sweepKeptDates(provider, account, androidCalId, rows, eventMappings, calLogName)"))
        val plan = between("private fun planUpdateGuests(", "private fun guestsAddedInWeb(")
        assertTrue(plan, plan.contains("knowing = knownFromProton(updateUid, currentEmails - own,") && plan.contains("!madeByThisApp(updateUid)"))
        assertTrue(plan, plan.contains("(suppressAttendeeEmails || !prefs.getBoolean(SyncPreferences.sendCalendarInvitesKey(account.name), false))"))
        // The nine parts the last review took out without a test noticing.
        val leftover = between("private fun isStrangersLeftover(", "private fun keepGuestsDate(")
        assertTrue(leftover, leftover.contains("!isOwnAddress(organizer, own) && ownsCalendar(account, calInfo) && !isRowLive(provider, series)"))
        assertTrue(between("private fun sendReplies(", "private suspend fun declineBeforeDeletion(").contains("{ InviteReply.current(it, System.currentTimeMillis()) }"))
        assertTrue(answer, answer.contains("if (replies && !rsvpRetryable) updateReplies(account, protonEventId) { null }"))
        assertTrue(decline, decline.contains("if (entries.any { it.status == PROTON_STATUS_DECLINED }) updateReplies("))
        assertTrue(adapter.contains("sent.isNotEmpty() || prefs.contains(key) || !madeByThisApp(uid)"))
        assertTrue(adapter.contains("guests - prefs.getStringSet(\"invite_failed_\$eventId\", null).orEmpty()"))
        assertTrue(File("src/main/java/me/proton/sync/calendar/UnsureEmailSettle.kt").readText().contains("if (!others) remove(\"invite_dates_owed_\$event\")"))
        assertTrue(plan, plan.contains("orEmpty().any { it in parts.exdateStr }"))
        // A guest who may know of the event always hears of its end (the emails' fourth review: a rule to spare the never invited missed others).
        assertFalse(adapter.contains("neverInvited"))
        assertEquals("whatever record the event has", 2, Regex("val invitedBefore = invitedBeforeRecords\\(").findAll(adapter).count())
        val emails = between("private fun sendUpdateInviteEmails(", "private fun invitedBeforeRecords(")
        assertEquals("no empty first record of an event this app made", 2, Regex("if \\(keepsSentRecord\\(").findAll(emails).count())
        assertTrue(emails, emails.contains("result.notReached intersect recipients.updatees)") && emails.contains("result.sent + invitedBefore") && emails.contains("alsoChanged = plan.alsoChanged"))
        assertTrue(plan, plan.contains("alsoChanged = seriesChanged || (prevFailed - prefs.getStringSet(\"invite_unreachable_\$protonEventId\", null).orEmpty()).isNotEmpty() || owed.updatees.isNotEmpty()"))
        assertTrue(decline, decline.contains(".ifEmpty { if (cancelled) emptyList() else listOfNotNull(declinedUnsent("))
        val unsent = between("private fun declinedUnsent(", "private fun queueDecline(")
        assertTrue(unsent, unsent.contains(") == false) return null") && unsent.contains("ATTENDEE_STATUS_DECLINED) return null") && unsent.contains("it.status == PROTON_STATUS_NEEDS_ACTION"))
        assertTrue("not for one date of a series, whose guests may know of it", adapter.contains("if (event.originalId == null) { putStringSet(\"invite_sent_\$createdProtonEventId\", emptySet()) putStringSet(\"invite_uninvited_\$createdProtonEventId\", allEmails) }"))
        assertTrue(between("private suspend fun bringNewerCopy(", "private fun withTimesOf(").contains("if (!deleted) return withTimesOf("))
        assertTrue(File("src/main/java/me/proton/sync/calendar/CalendarMapper.kt").readText().contains("val isSelf = isOwnAddress("))
        val edit = between("private suspend fun deleteCancelledSingleEdit(", "private fun logSingleEditDeletion(")
        assertTrue(edit, edit.indexOf("deleted = edit.tombstone)") in 0 until edit.indexOf("apiClient.syncCalendarEvents("))
    }
}
