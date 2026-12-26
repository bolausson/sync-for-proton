package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B-126: guests who heard of nothing, twice, or not at all. */
class GuestEmailRulesTest {

    private fun source(name: String) = File("src/main/java/me/proton/sync/calendar/$name").readText().replace(Regex("\\s+"), " ")

    @Test
    fun `an event whose invitations never got out is deleted without a cancellation`() {
        val guests = setOf("ann@example.test", "ben@example.test")
        assertEquals(emptySet<String>(), deletedEventGuests(guests, guests, asSynced = true, sent = emptySet(), failed = guests))
        // One of them was reached, by an earlier email or by Proton's own client.
        assertEquals(setOf("ben@example.test"), deletedEventGuests(guests, guests, asSynced = false, sent = setOf("Ben@example.test"), failed = guests))
        assertEquals(guests, deletedEventGuests(guests, guests, asSynced = true))
        assertTrue(source("CalendarSyncAdapter.kt").contains("else prefs.getStringSet(\"invite_failed_\${mapping.protonEventId}\", null).orEmpty() )"))
    }

    @Test
    fun `a failed email of an older version says nothing about who has the event (full review)`() {
        // 2.2.10 wrote the same record for an email that never went and for one whose answer got lost, and never took its count back.
        val adapter = source("CalendarSyncAdapter.kt")
        val once = adapter.substringAfter("private fun keepOlderFailures(").substringBefore(" fun ")
        assertTrue(once, once.contains("if (prefs.contains(UNCLEAR_FAILURES)) return"))
        assertTrue(once, once.contains("keys.filter { it.startsWith(\"invite_retry_count_\") }.forEach { edit.remove(it) } edit.commit()"))
        val run = adapter.indexOf("keepOlderFailures() noteSeriesGuests(account, provider) readAnsweredAgain(account) performCalendarSync(")
        assertTrue("before the run records anything of its own, and before its download", run > 0)
        val mail = adapter.substringAfter("private fun mailDeletionCancellations(").substringBefore(" fun ")
        assertTrue(mail, mail.contains("failed = if (mapping.protonEventId in prefs.getStringSet(UNCLEAR_FAILURES, null).orEmpty()) emptySet() else"))
    }

    @Test
    fun `after a change made elsewhere the end is for every guest, and the email that failed still goes (full review)`() {
        val adapter = source("CalendarSyncAdapter.kt")
        val other = adapter.substringAfter("private fun forgetOwedOfOtherVersion(").substringBefore("/**")
        assertTrue(other, other.contains("SentUpdate.isCopyOf(existing.updateSent, event)) return"))
        assertTrue("one not known to have gone too", other.contains("UnsureEmailStore.read(prefs, existing.accountName).none { it.eventId == event.id && it.kind != UnsureEmail.CANCELLATION } ) return"))
        assertTrue(other, other.contains("putStringSet(UNCLEAR_FAILURES, prefs.getStringSet(UNCLEAR_FAILURES, null).orEmpty() + event.id)"))
        // That version may concern no guest, or only one that was added: taken for told, the others never got their invitation.
        assertFalse(other, other.contains("putStringSet(\"invite_sent_") || other.contains("remove(\"invite_failed_"))
        val forget = adapter.substringAfter("private fun forgetInviteRecords(").substringBefore(" fun ")
        assertTrue(forget, forget.contains("putStringSet(UNCLEAR_FAILURES, unclear - protonEventId)"))
    }

    @Test
    fun `a guest who joined the series after one date was changed was not taken off it (full review)`() {
        val ann = "ann@example.test"; val ben = "ben@example.test"; val dan = "dan@example.test"
        fun made(series: Map<String, Long>, occurrence: List<Long>, record: Set<String>?) = SeriesGuests.whenMade(series, occurrence, record)
        // Added on the phone after the date was changed: a later row.
        assertEquals(setOf(ann, ben), made(mapOf(ann to 1L, ben to 2L, dan to 5L), listOf(3L, 4L), null))
        // Before it: taken off that date, if the date lacks them.
        assertEquals(setOf(ann, ben, dan), made(mapOf(ann to 1L, ben to 2L, dan to 3L), listOf(4L, 5L), setOf(ann, ben)))
        // The series' rows written anew since: its record tells.
        assertEquals(setOf(ann, ben), made(mapOf(ann to 7L, ben to 8L, dan to 9L), listOf(3L, 4L), setOf(ann, ben)))
        assertEquals(emptySet<String>(), made(mapOf(ann to 7L, dan to 9L), listOf(3L), null))
        // Everybody taken off the date.
        assertEquals(setOf(ann, ben), made(mapOf(ann to 1L, ben to 2L), emptyList(), null))
        val prefs = me.proton.sync.contacts.FakePrefs()
        SeriesGuests.write(prefs, "bob", mapOf(12L to setOf(ann, ben), 13L to emptySet()))
        assertEquals(mapOf(12L to setOf(ann, ben), 13L to emptySet<String>()), SeriesGuests.read(prefs, "bob"))
        assertEquals(emptyMap<Long, Set<String>>(), SeriesGuests.read(prefs, "ann"))
        SeriesGuests.write(prefs, "bob", emptyMap())
        assertEquals(null, prefs.getStringSet(SeriesGuests.key("bob"), null))
        val adapter = source("CalendarSyncAdapter.kt")
        assertTrue("the note of the sync that first met it stays", adapter.contains("before[row] ?: seriesGuestsByRows(account, provider, series, row)"))
        assertTrue("who joined later has the date from the series", adapter.contains(") + joinedAfterEdit(provider, account, androidEventId, mapping) if (guests.isEmpty()) return"))
        assertTrue(adapter.contains(".putStringSet(\"invite_series_guests_\$createdProtonEventId\", seriesGuestsWhenMade(account, provider, originalId, androidEventId)).apply()"))
        assertTrue("also of a series without guests then", adapter.contains("if (originalId != null && createdProtonEventId != null) PreferenceManager"))
        // One who joined since the last sync gets an invitation without that date; one web's download just brought had web's with it.
        val send = adapter.substringAfter("private suspend fun sendCancelledSingleEdits(").substringBefore("private suspend fun ")
        assertTrue(send, send.indexOf("noteSeriesRecords(account, provider)") in 0 until send.indexOf("leaveEditsToSeries("))
        assertTrue(adapter.contains("}?.protonEventId }.associateWith { seriesRecord(prefs, it).orEmpty() }"))
        assertTrue(adapter.contains("val told = seriesRecordsAtStart[series] ?: seriesRecord(prefs, series).orEmpty()"))
    }

    @Test
    fun `a guest added in Proton web joins the record the app keeps itself`() {
        fun record(phone: List<String>, current: Set<String>?, owns: Boolean = true, pending: Set<String> = emptySet()) =
            downloadedGuestRecord(phone.isNotEmpty(), { phone }, current, owns, pending, keep = emptySet())
        assertEquals(setOf("ann@example.test", "ben@example.test"), record(listOf("ann@example.test", "Ben@example.test"), setOf("ann@example.test")))
        assertNull("nobody new", record(listOf("ann@example.test"), setOf("ann@example.test")))
        // One taken off there leaves it, so put back on the phone they are new and invited; not the user, nor one a sent update is
        // still to tell (review of B-126).
        fun left(phone: List<String>, keep: Set<String> = emptySet()) =
            downloadedGuestRecord(phone.isNotEmpty(), { phone }, setOf("ann@example.test", "cat@example.test", "me@example.test"), true, emptySet(), keep + "me@example.test")
        assertEquals(setOf("ann@example.test", "me@example.test"), left(listOf("ann@example.test", "me@example.test")))
        assertNull(left(listOf("ann@example.test"), keep = setOf("cat@example.test")))
        assertEquals("all taken off there", setOf("me@example.test"), left(emptyList()))
        assertNull(record(listOf("ann@example.test", "ben@example.test"), setOf("ann@example.test"), pending = setOf("ben@example.test")))
        // Taken off on the phone then: told, and named to Proton. Still there: an update, no second invitation.
        fun plan(current: Set<String>) = planInviteRecipients(
            previous = setOf("ann@example.test", "ben@example.test"), current = current, own = emptySet(), prevSent = setOf("ann@example.test"), prevFailed = emptySet(),
            sendInvites = true, sendUpdates = true, sendCancellations = true, sharedChanged = true,
            onServer = current, recordedOnServer = setOf("ann@example.test", "ben@example.test") - current
        )
        assertEquals(setOf("ben@example.test"), plan(setOf("ann@example.test")).removed)
        with(plan(setOf("ann@example.test", "ben@example.test"))) {
            assertEquals(emptySet<String>(), invitees)
            assertEquals(setOf("ann@example.test", "ben@example.test"), updatees)
        }
    }

    @Test
    fun `a guest the download put on the record counts as reached, at the one-time look too (review of B-126)`() {
        val adapter = source("CalendarSyncAdapter.kt")
        val record = adapter.substringAfter("private fun recordGuestBaseline(").substringBefore(" private fun ")
        assertTrue(record, record.contains("val renews = onlyIfAbsent && prefs.contains(key) && !owned if (renews && !again) return"))
        assertTrue(record, record.contains("if (owned) edit.putStringSet(\"invite_sent_\${event.id}\", (sent + (record - current.orEmpty())) - (current.orEmpty() - record))"))
        // Only where the phone's guests are Proton's: not a list cut short, an event listed without its content, nor a guest edit of
        // the phone's that Proton refused, whose row is clean (second review).
        assertTrue(record, record.contains("if ((owned || renews) && !GuestBaseline.areProtons(phone, tokens, own, listOf(event.uid))) return"))
        assertTrue(record, record.contains("val tokens = event.effectiveAttendees?.takeUnless { event.attendeesInfo?.moreAttendees == 1 }?.map { it.token }"))
        assertTrue(record, record.contains("keep = own + prefs.getStringSet(\"invite_removed_\${event.id}\", null).orEmpty().map { normalizeGuestEmail(it) }"))
        val uid = "uid-1@example.test"
        fun tokens(vararg emails: String) = emails.map { attendeeToken(uid, it) }
        val guests = setOf("ann@example.test", "dan@example.test")
        assertFalse(GuestBaseline.areProtons(guests, null, emptySet(), listOf(uid)))
        assertFalse(GuestBaseline.areProtons(guests, tokens("ann@example.test", "cat@example.test"), emptySet(), listOf(uid)))
        assertTrue(GuestBaseline.areProtons(guests, tokens("ann@example.test", "dan@example.test", "me@example.test"), setOf("me@example.test"), listOf(uid)))
        // One update fails: still told of the end, and tried again under the updates' switch.
        val ben = setOf("ben@example.test")
        val both = ben + "ann@example.test"
        assertEquals(both, deletedEventGuests(both, both, asSynced = true, sent = both, failed = ben))
        val next = planInviteRecipients(
            previous = both, current = both, own = emptySet(), prevSent = both, prevFailed = ben,
            sendInvites = false, sendUpdates = true, sendCancellations = true, sharedChanged = false, onServer = both
        )
        assertEquals(ben, next.updatees)
        // One who answered: told of the end.
        assertTrue(adapter.contains("rows.filter { it.status in ANSWERED }.map { it.email }, failed ="))
    }

    @Test
    fun `only busy or free is no change for the guests, beside a deleted occurrence too`() {
        val at = EventConflictGuard.SHARED_COLUMNS.indexOf(android.provider.CalendarContract.Events.AVAILABILITY)
        val before = EventConflictGuard.SHARED_COLUMNS.map { null as String? }.toMutableList().also { it[0] = "Lunch"; it[at] = "0" }
        val baseline = EventConflictGuard.fingerprintOf(before)
        fun changed(i: Int, value: String?) = before.toMutableList().also { it[i] = value }
        assertFalse(guestsSeeAChange(before, baseline))
        for (busy in listOf("1", "2", null)) assertFalse("$busy", guestsSeeAChange(changed(at, busy), baseline))
        assertTrue(guestsSeeAChange(changed(0, "Dinner"), baseline))
        assertTrue(guestsSeeAChange(changed(0, "Dinner").also { it[at] = "1" }, baseline))
        assertTrue(guestsSeeAChange(before, null))
        assertFalse(CancelledSingleEdits.ownChange(changed(at, "1"), baseline, emptySet()))
        assertFalse(CancelledSingleEdits.ownChange(changed(at, "1").also { it[EventConflictGuard.COLUMN_EXDATE] = "20261208T100000Z" }, baseline, setOf("20261208T100000Z")))
        assertTrue(CancelledSingleEdits.ownChange(changed(0, "Dinner"), baseline, setOf("20261208T100000Z")))
        val adapter = source("CalendarSyncAdapter.kt")
        assertTrue(adapter.contains("if (apart == null && datesTold.isEmpty()) return guestsSeeAChange(read.shared, baseline)"))
        // An event from before the baseline gets one while it is unchanged, never from a row with an unsent edit.
        assertTrue(adapter.contains("localId !in locallyDirtyIds && existing.sharedFingerprint == null) {"))
        assertTrue("read before the look for an edit", adapter.contains("EventConflictGuard.readSharedValues(provider, localId)?.takeUnless { editedByAnApp(provider, localId) }"))
        assertTrue(adapter.contains("shared[EventConflictGuard.COLUMN_DTSTART]?.toLongOrNull() == event.startTime * 1000"))
    }

    private val refused = DraftSending.Answer(422, "{\"Code\":2001,\"Error\":\"Invalid\"}")
    private val alreadySent = DraftSending.Answer(422, "{\"Code\":2500,\"Error\":\"Message already sent\"}")
    private val taken = DraftSending.Answer(200, null)
    private val notYet = DraftSending.Answer(400, "not yet")

    /** What becomes of a draft whose tries give [answers] (null: the connection broke), Proton saying then whether it [sent] it. */
    private fun sending(vararg answers: DraftSending.Answer?, sent: Boolean = false): Triple<DraftSending.Outcome, Int, Int> {
        var tries = 0
        var asked = 0
        val result = kotlinx.coroutines.runBlocking {
            DraftSending.run(
                send = { answers[tries++] ?: throw java.io.IOException("lost") }, isSent = { asked++; sent },
                notReadable = { it === notYet }, wait = { }
            )
        }
        return Triple(result.outcome, tries, asked)
    }

    @Test
    fun `an email whose answer was lost goes out once`() {
        val (SENT, REFUSED, UNKNOWN) = DraftSending.Outcome.entries
        assertEquals(Triple(SENT, 1, 0), sending(taken))
        assertEquals("the network library had asked twice", Triple(SENT, 1, 0), sending(alreadySent))
        assertEquals("the same draft again", Triple(SENT, 2, 0), sending(null, alreadySent))
        assertEquals("it had not arrived", Triple(SENT, 2, 0), sending(null, taken))
        assertEquals("a server error says nothing", Triple(SENT, 2, 0), sending(DraftSending.Answer(503, "x"), alreadySent))
        assertEquals("Proton knows", Triple(SENT, 2, 1), sending(null, null, sent = true))
        // "Not sent" right after a lost request may come too early: asked again later, not sent again.
        assertEquals("nobody knows", Triple(UNKNOWN, 2, 1), sending(null, null))
        assertEquals("nor after a refusal", Triple(UNKNOWN, 2, 1), sending(null, refused))
        // As before: a refusal is one at once, and a draft Proton has not stored yet is asked for again.
        assertEquals(Triple(REFUSED, 1, 0), sending(refused))
        assertEquals(Triple(SENT, 3, 0), sending(notYet, notYet, taken))
        assertEquals(Triple(REFUSED, 4, 0), sending(notYet, notYet, notYet, notYet))
        assertEquals("a refusal after a lost answer", Triple(SENT, 2, 1), sending(null, refused, sent = true))
    }

    private fun recipients(
        failed: Set<String>, answered: Set<String> = emptySet(), sent: Set<String> = emptySet(), invites: Boolean = true, updates: Boolean = true, changed: Boolean = false
    ) = planInviteRecipients(
        previous = setOf("ann@example.test", "ben@example.test"), current = setOf("ann@example.test", "ben@example.test"), own = emptySet(), prevSent = sent, prevFailed = failed,
        sendInvites = invites, sendUpdates = updates, sendCancellations = true, sharedChanged = changed, answered = answered
    )

    @Test
    fun `a failed invitation is not sent to one who has answered, nor as an update once invitations are off`() {
        val ann = setOf("ann@example.test")
        assertEquals(ann, recipients(failed = ann).invitees)
        with(recipients(failed = ann, answered = ann)) {
            assertTrue(isEmpty)
            assertEquals("counts as reached", ann, alreadyReached)
        }
        assertTrue("invitations switched off meanwhile", recipients(failed = ann, invites = false).isEmpty)
        // An update that failed goes again, whatever the guest had answered to the event before.
        assertEquals(ann, recipients(failed = ann, answered = ann, sent = ann).updatees)
        assertEquals(ann, recipients(failed = ann, sent = ann, invites = false).updatees)
        // One who has answered hears of the next change as everybody does.
        assertEquals(setOf("ann@example.test", "ben@example.test"), recipients(failed = ann, answered = ann, changed = true).updatees)
    }

    @Test
    fun `an email that failed goes again for an occurrence deleted on the phone, and a silent upload names its event`() {
        val adapter = source("CalendarSyncAdapter.kt")
        val waits = adapter.substringAfter("private fun invitesWait(").substringBefore(" fun ")
        assertTrue(waits, waits.contains("if (!isRowDirty(provider, androidEventId)) SyncUtils.markCalendarEventDirty(provider, account, androidEventId, TAG) return true"))
        assertTrue(waits, waits.contains("val strike = if (silent && prefs.contains(key) && !prefs.getStringSet(\"invite_failed_\$protonEventId\", null).isNullOrEmpty()) 0 else nextInviteStrike(prefs.getInt(key, 0), failed)"))
        assertEquals("the create and the update", 2, adapter.split(", suppressAttendeeEmails)) clearSentEdit(").size - 1)
    }

    @Test
    fun `an occurrence nobody is told of goes up as the organiser's own, until its guests hear of it`() {
        val adapter = source("CalendarSyncAdapter.kt")
        assertTrue(adapter.contains("isPersonalSingleEdit = overridePlan?.personalEdit == true,"))
        assertTrue("no copy of it for a Proton guest", adapter.contains("attendees = if (overridePlan?.personalEdit == true) emptyList() else attendees,"))
        assertTrue(adapter.contains("isPersonalSingleEdit = guestPlan.personalEdit,"))
        assertTrue(adapter.contains("addedToProton = if (wasPersonal && !personalEdit) currentEmails - own else guestsNewToProton("))
        assertTrue(adapter.contains("if (!guestPlan.personalEdit) PreferenceManager.getDefaultSharedPreferences(context).edit().remove(\"invite_personal_edit_\$protonEventId\").apply()"))
        // Proton says whether it still is one; the phone's note counts only where Proton could not be read (second review).
        assertTrue(adapter.contains("val wasPersonal = (existingEvent?.isPersonalSingleEdit ?: server?.personalSingleEdit)?.let { DeletedSeries.organizersOwn(it) } ?: prefs.getBoolean(\"invite_personal_edit_\$protonEventId\", false)"))
        assertTrue(adapter.contains("personalSingleEdit = event.isPersonalSingleEdit"))
        assertTrue(adapter.contains("personalEdit = personalEdit, alsoChanged = alsoChanged )"))
        assertTrue(planGuestStatuses(emptyList(), null, 0, InviteRecipients.NONE, breaking = false, personalEdit = true).personalEdit)
        assertFalse(planGuestStatuses(emptyList(), null, 0, InviteRecipients.NONE, breaking = false).personalEdit)
    }

    @Test
    fun `an occurrence given back is told, and a guest taken off one hears of it`() {
        val series = EventConflictGuard.SHARED_COLUMNS.map { null as String? }.toMutableList().also { it[0] = "Lunch"; it[EventConflictGuard.COLUMN_EVENT_TIMEZONE] = "UTC" }
        val guests = setOf("ann@example.test")
        val instance = java.time.Instant.parse("2026-12-24T10:00:00Z").toEpochMilli()
        assertTrue(guestsSeeNoDifference(series, series, moved = false, guests, guests, instance))
        val without = series.toMutableList().also { it[EventConflictGuard.COLUMN_EXDATE] = "20261224T100000Z" }
        assertFalse(guestsSeeNoDifference(series, without, moved = false, guests, guests, instance))
        assertTrue("another date", guestsSeeNoDifference(series, without, moved = false, guests, guests, instance + 86_400_000))

        val all = listOf("Ann@example.test", "ben@example.test", "cat@example.test", "me@example.test", "Room 1")
        assertEquals(setOf("ben@example.test", "cat@example.test"), guestsTakenOff(all, listOf("ann@example.test"), setOf("me@example.test")))
        assertEquals(emptySet<String>(), guestsTakenOff(all, all, emptySet()))
        val adapter = source("CalendarSyncAdapter.kt")
        assertTrue(adapter.contains("if (originalId != null && createdProtonEventId != null && !suppressAttendeeEmails) { tellGuestsTakenOff("))
        assertTrue("before the others' email, which takes seconds", adapter.indexOf("{ tellGuestsTakenOff(") in 0 until adapter.indexOf("val hasFailedInvites = sendCreateInvites("))
        val tell = adapter.substringAfter("private fun tellGuestsTakenOff(").substringBefore(" private fun ")
        // A row made without any guest rows took nobody off (second review).
        assertTrue(tell, tell.contains("if (attendees.isEmpty() && readHasAttendeeData(provider, rowId) != 1) return"))
        // Whoever has not got the series' own invitation yet hears of it afterwards, by the queue.
        assertTrue(tell, tell.contains("val later = if (series == null) gone else (gone intersect (seriesGuestsUnreached(prefs, series) + unsure)) + (if (record == null) emptySet() else gone - record)"))
        assertTrue(tell, tell.contains(") intersect seriesGuestsWhenMade(account, provider, seriesId, rowId) if (gone.isEmpty()) return"))
        assertTrue(tell, tell.contains(".filter { it.eventId == series && it.kind == UnsureEmail.INVITATION }.flatMap { it.recipients }"))
        assertTrue(tell, tell.contains("PendingCancellations.enqueue(it, PendingCancellations.firstFailure(PendingCancellations.of(event, named(later), wholeEvent = false)"))
        assertTrue(tell, tell.contains("sendOrQueueCancellations(account, prefs, event, named(gone - later), wholeEvent = false,"))
        // The date of an occurrence given back is its own, not the row's.
        assertTrue(adapter.contains("personalEdit = unseen"))
    }
}
