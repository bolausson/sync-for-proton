package me.proton.sync.calendar

import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B-126: an email to an event's guests whose sending is not known is never sent again by itself (UnsureEmails). */
class UnsureEmailsTest {

    private val ann = "ann@example.test"
    private val ben = "ben@example.test"
    private val cat = "cat@example.test"
    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private val day = 24 * 60 * minute

    private fun email(
        kind: String = UnsureEmail.INVITATION, to: Set<String> = setOf(ann, ben), id: String = "draft-1", rec: String? = null, again: Set<String> = emptySet(),
        at: Long = now - 5 * minute, cancellation: PendingCancellation? = null
    ) = UnsureEmail(id, kind, "event-1", "uid-1", rec, "Lunch", to, again, at, cancellation = cancellation)

    private fun source(name: String) = File("src/main/java/me/proton/sync/$name").readText().replace(Regex("\\s+"), " ")

    private fun plan(records: UnsureEmails.Records, current: Set<String>, changed: Boolean = false, answered: Set<String> = emptySet(), onProton: Set<String>? = current) = planInviteRecipients(
        previous = records.list, current = current, own = emptySet(), prevSent = records.sent, prevFailed = records.failed, sendInvites = true, sendUpdates = true,
        sendCancellations = true, sharedChanged = changed, onServer = onProton, pending = records.pending, answered = answered
    )

    @Test
    fun `only a message Proton still has as a draft goes again, and the user is asked where Proton cannot say`() {
        fun next(answer: UnsureEmails.Answer, age: Long) = UnsureEmails.next(email(at = now - age), answer, now)
        val (SENT, NOT_SENT, GONE, NONE) = UnsureEmails.Answer.entries
        for (age in listOf(0L, 5 * minute, 3 * day)) assertEquals(UnsureEmails.Step.REACHED, next(SENT, age))
        // Proton may still be at it.
        for (answer in listOf(NOT_SENT, GONE, NONE)) assertEquals(UnsureEmails.Step.WAIT, next(answer, minute))
        assertEquals(UnsureEmails.Step.SEND_AGAIN, next(NOT_SENT, 5 * minute))
        assertEquals(UnsureEmails.Step.ASK_USER, next(GONE, 5 * minute))
        assertEquals(UnsureEmails.Step.WAIT, next(NONE, 5 * minute))
        assertEquals(UnsureEmails.Step.ASK_USER, next(NONE, 2 * day))
        // Asked about in a few minutes, once: not again for one Proton gave no answer about.
        val counted = email(at = now - minute).copy(looked = true)
        assertTrue(UnsureEmails.askSoon(listOf(counted), now))
        assertFalse(UnsureEmails.askSoon(listOf(counted.copy(sentAt = now - UnsureEmails.ASK_AGAIN_MINUTES * minute)), now))
        assertTrue("one of a run that took longer", UnsureEmails.askSoon(listOf(email(at = now - 10 * minute)), now))
        assertTrue(UnsureEmails.ASK_AGAIN_MINUTES * minute > UnsureEmails.SETTLED_AFTER_MS)
        assertEquals("forgotten after a month", UnsureEmails.Step.REACHED, next(GONE, 31 * day))
        assertEquals("but not one known not to have gone", UnsureEmails.Step.SEND_AGAIN, next(NOT_SENT, 31 * day))
        assertEquals("the clock set back since", UnsureEmails.Step.SEND_AGAIN, next(NOT_SENT, -day))
    }

    @Test
    fun `Proton's answers about a message`() {
        fun flags(flags: Double) = mapOf("Message" to mapOf("Flags" to flags))
        assertEquals(UnsureEmails.Answer.SENT, DraftSending.answerOf(200, flags(8198.0), null))
        assertEquals(UnsureEmails.Answer.NOT_SENT, DraftSending.answerOf(200, flags(12.0), null))
        assertEquals(UnsureEmails.Answer.NONE, DraftSending.answerOf(200, emptyMap<String, Any>(), null))
        assertEquals(UnsureEmails.Answer.GONE, DraftSending.answerOf(404, null, "x"))
        assertEquals(UnsureEmails.Answer.GONE, DraftSending.answerOf(422, null, "{\"Code\":2501,\"Error\":\"Message does not exist\"}"))
        for (code in listOf(401, 422, 429, 500, 503)) assertEquals("$code", UnsureEmails.Answer.NONE, DraftSending.answerOf(code, null, "{\"Code\":2001}"))
    }

    @Test
    fun `whatever changes before the next sync, nobody is mailed twice and nobody misses the end`() {
        // A new event's create had noted its guests as failed until its emails were out (rememberInvitations).
        val before = UnsureEmails.Records(setOf(ann, ben), emptySet(), setOf(ann, ben), emptySet(), emptySet())
        val waiting = UnsureEmails.reached(before, email())
        assertTrue("the next sync", plan(waiting, setOf(ann, ben)).isEmpty)
        assertTrue("Ann accepted", plan(waiting, setOf(ann, ben), answered = setOf(ann)).isEmpty)
        assertEquals("Cat was added", setOf(cat), plan(waiting, setOf(ann, ben, cat), onProton = setOf(ann, ben)).invitees)
        assertEquals("Ann was taken off: she is told", setOf(ann), plan(waiting, setOf(ben)).removed)
        assertEquals("the event is deleted: both are told", setOf(ann, ben), deletedEventGuests(waiting.list, setOf(ann, ben), true, waiting.sent, waiting.failed))
        assertEquals("a change: an update", setOf(ann, ben), plan(waiting, setOf(ann, ben), changed = true).updatees)
        // The app ended between an update that added Cat and its email: she was pending, and in no record.
        val died = UnsureEmails.reached(UnsureEmails.Records(setOf(ann), setOf(ann), emptySet(), setOf(cat), emptySet()), email(to = setOf(cat)))
        assertTrue(plan(died, setOf(ann, cat)).isEmpty)
        assertTrue("Proton's guest list could not be read", plan(died, setOf(ann, cat), onProton = null).isEmpty)
    }

    @Test
    fun `one that did not go is sent as what it was`() {
        val waiting = UnsureEmails.Records(setOf(ann, ben), setOf(ann, ben), emptySet(), emptySet(), emptySet())
        val invitation = UnsureEmails.notSent(waiting, email(to = setOf(ann)))
        assertEquals(setOf(ann), plan(invitation, setOf(ann, ben)).invitees)
        assertTrue(plan(invitation, setOf(ann, ben)).updatees.isEmpty())
        assertEquals("deleted meanwhile: only Ben knows of it", setOf(ben), deletedEventGuests(invitation.list, setOf(ann, ben), true, invitation.sent, invitation.failed))
        val update = UnsureEmails.notSent(waiting, email(UnsureEmail.UPDATE, to = setOf(ann, ben), again = setOf(ben)))
        assertEquals(setOf(ann, ben), plan(update, setOf(ann, ben)).updatees)
        assertEquals("asked for the answer again", setOf(ben), update.reask)
        // An invitation and a later update, neither of them out, the later one looked at first: an invitation.
        val both = UnsureEmails.notSent(update, email())
        assertEquals(setOf(ann, ben), plan(both, setOf(ann, ben)).invitees)
    }

    @Test
    fun `a later email that got there ends the question about an earlier one`() {
        val series = email(id = "a")
        val occurrence = email(UnsureEmail.UPDATE, id = "b", rec = "RECURRENCE-ID:20270101T100000Z")
        val other = email(id = "c").copy(uid = "uid-2")
        val all = listOf(series, occurrence, other)
        assertEquals(listOf(setOf(ben), setOf(ann, ben), setOf(ann, ben)), UnsureEmails.superseded(all, "uid-1", series.key, false, setOf(ann)).map { it.recipients })
        assertEquals(listOf("b", "c"), UnsureEmails.superseded(all, "uid-1", series.key, false, setOf(ann, ben)).map { it.draftId })
        assertEquals("the event is off", listOf("c"), UnsureEmails.superseded(all, "uid-1", series.key, true, setOf(ann, ben)).map { it.draftId })
    }

    @Test
    fun `a cancellation goes again through the queue, with its tries counted on`() {
        val entry = PendingCancellation(
            "uid-1", null, null, "Lunch", null, now, now + minute, "UTC", false, 2, "me@example.test", null,
            listOf(PendingRecipient(ann, null), PendingRecipient(ben, null)), true, createdAt = now - day, attempts = 2, nextAttemptAt = 0
        )
        val again = UnsureEmails.cancellationAgain(email(UnsureEmail.CANCELLATION, to = setOf(ann), cancellation = entry), now, byUser = false)!!
        assertEquals(listOf(ann), again.recipients.map { it.email })
        assertEquals(3, again.attempts)
        assertEquals(now - day, again.createdAt)
        assertEquals("this run", listOf(again), PendingCancellations.due(listOf(again), now))
        assertNull(UnsureEmails.cancellationAgain(email(cancellation = entry.copy(attempts = 4)), now, byUser = false))
        assertEquals(1, UnsureEmails.cancellationAgain(email(cancellation = entry.copy(attempts = 4)), now, byUser = true)!!.attempts)
        assertEquals("a first one", now, UnsureEmails.cancellationAgain(email(cancellation = entry.copy(attempts = 0, createdAt = 0)), now, byUser = false)!!.createdAt)
        assertNull(UnsureEmails.cancellationAgain(email(), now, byUser = true))
    }

    @Test
    fun `the note outlives the app, is dealt with once, and names nobody in the log`() {
        val prefs = FakePrefs()
        val entry = PendingCancellations.of(
            CalendarInviteSender.EventInfo("uid-1", "Lunch", null, null, now, now, "UTC", false, "me@example.test", emptyList(), null, null), emptyList(), true
        )
        val one = email(again = setOf(ben), cancellation = entry)
        UnsureEmailStore.update(prefs, "bob") { it + one + email(id = "draft-2") }
        assertEquals(listOf(one, email(id = "draft-2")), UnsureEmailStore.read(prefs, "bob"))
        assertEquals(one, UnsureEmailStore.take(prefs, "bob", "draft-1"))
        assertNull(UnsureEmailStore.take(prefs, "bob", "draft-1"))
        UnsureEmailStore.take(prefs, "bob", "draft-2")
        assertFalse(prefs.contains(UnsureEmailStore.key("bob")))
        for (word in listOf("example", "Lunch")) assertFalse(word, word in one.toString())
        for (broken in listOf(null, "", "{", "[null]", "[{\"draftId\":\"x\"}]")) assertEquals(emptyList<UnsureEmail>(), UnsureEmails.decode(broken))
        UnsureEmailStore.write(prefs, "event-1", UnsureEmails.Records(setOf(ann), setOf(ann), emptySet(), emptySet(), emptySet()), settled = true)
        assertEquals(UnsureEmails.Records(setOf(ann), setOf(ann), emptySet(), emptySet(), emptySet()), UnsureEmailStore.records(prefs, "event-1"))
    }

    @Test
    fun `it is noted before Proton is asked to send, and looked at before an upload plans its emails`() {
        val sender = source("calendar/CalendarInviteSender.kt")
        val noted = sender.indexOf("UnsureEmailStore.update(prefs, accountName) { it + note }")
        assertTrue(noted > sender.indexOf("deleteDraft(apiClient, accountName, draftId) throw e"))
        assertTrue(noted in 0 until sender.indexOf("val result = DraftSending.run("))
        val unknown = sender.substringAfter("if (result.outcome == DraftSending.Outcome.UNKNOWN) {").substringBefore("}  // Proton's")
        // Its guests count as reached: neither an invitation again nor a cancellation missed.
        assertTrue(unknown, unknown.substringBefore("// Proton's answer is there").let { "return SendResult(resolved.map { it.attendee.email.lowercase() }.toSet(), failed, unreachable)" in it && "deleteDraft(" !in it })
        assertTrue(sender.contains("val others = all.filter { it.draftId != draftId }"))
        val adapter = source("calendar/CalendarSyncAdapter.kt")
        val upload = adapter.substringAfter("private suspend fun uploadDirtyEvents(")
        assertTrue(upload.indexOf("settleUnsureEmails(account, provider)") in 0 until upload.indexOf("uploadDirtyRows(account, provider, syncResult, calendars)"))
        val settle = adapter.substringAfter("private fun settleUnsureEmails(").substringBefore(" private fun ")
        assertTrue(settle, settle.contains(".run(mayMail = FullResyncRuns.open(context, account.name, FullResyncRecord.TYPE_CALENDAR, TAG) == null)"))
        assertTrue(settle, settle.contains("ask = { id -> runBlocking { CalendarInviteSender.askProton(apiClient, account.name, id) } }"))
        assertTrue(settle, settle.contains("markEdited = { row -> SyncUtils.markCalendarEventDirty(provider, account, row, TAG) }"))
        assertTrue(settle, settle.contains("asked.sortedByDescending { it.sentAt }.take(MOST_EMAIL_QUESTIONS)) SyncNotificationHelper.showUnsureEmailPrompt(context, account.name, email)"))
        // The records at once, and Proton's refusal in them too.
        assertTrue(sender.indexOf("UnsureEmailStore.owedNoLonger(prefs, note)") > sender.indexOf("UnsureEmailStore.countAsReached(prefs, note)") && sender.indexOf("UnsureEmailStore.countAsReached(prefs, note)") > noted)
        assertTrue("one run is one try", sender.contains("tries = prefs.getInt(\"invite_retry_count_\${event.eventId}\", 0) + 1"))
        assertTrue("once", sender.contains("if (kind != UnsureEmail.CANCELLATION && !isReply) UnsureEmailStore.counted(prefs, accountName, draftId)"))
        assertTrue(sender.contains("UnsureEmails.notSent(UnsureEmailStore.records(prefs, event.eventId), note), settled = false)"))
        assertTrue("off the queue before the note goes", sender.indexOf("PendingCancellations.purgeReinvited(it, event.uid, note.recurrenceIdLine, guests)") in
            0 until sender.indexOf("val others = all.filter { it.draftId != draftId }"))
        // A cancellation is queued before it is made, and comes off the queue where it got there.
        val cancels = adapter.substringAfter("private fun sendOrQueueCancellations(").substringBefore(" private fun ")
        val order = listOf("PendingCancellations.enqueue(it, entry)", "inviteSender.sendCancellations(event, recipients, wholeEvent)", "PendingCancellations.purgeReinvited(it, event.uid, event.recurrenceIdLine, reached)").map { cancels.indexOf(it) }
        assertTrue(cancels, order.none { it < 0 } && order == order.sorted())
        // The follow-up sync, and what it is for.
        assertTrue(source("SyncWorker.kt").contains("SyncScheduling.requestSyncForEmails(applicationContext, emails, manual = inputData.getBoolean(KEY_MANUAL, false)) return Result.success()"))
        val asks = source("SyncScheduling.kt").substringAfter("internal fun requestSyncForEmails(").substringBefore(" private fun ")
        assertTrue(asks, asks.contains("UnsureEmailStore.read(prefs, accountName).isEmpty()) return"))
        assertTrue(asks, asks.contains("manualOnlyApplies = false) if (decision != BackgroundRequest.SEND) return"))
        assertTrue(source("calendar/RangeTrimPass.kt").contains("unsure.any { it.eventId == id } || prefs"))
        assertTrue(adapter.contains("eventId = createdProtonEventId, askedAgain = overridePlan?.askedAgain.orEmpty()"))
        assertTrue(adapter.contains(").copy( eventId = protonEventId, askedAgain = plan.askedAgain,"))
        assertTrue("the count of failures stands", adapter.contains("if (strike == null && UnsureEmailStore.read(prefs, account.name).any { it.eventId == protonEventId }) return false"))
        assertEquals("every sender notes", 5, adapter.split("prefs = prefs )").size)
    }

    @Test
    fun `the user's answer is carried out once, and dismissing says that it was sent`() {
        val receiver = source("calendar/UnsureEmailReceiver.kt")
        assertTrue(receiver.contains("ACTION_SEND_AGAIN -> true ACTION_WAS_SENT -> false"))
        assertTrue(receiver.contains("val sync = answered(prefs, account.name, draftId, again)") && receiver.contains("if (sync) requestSync(app, account)"))
        val shown = source("SyncNotificationHelper.kt").substringAfter("internal fun showUnsureEmailPrompt(").substringBefore(" fun retainUnsureEmailPrompts(")
        assertTrue(shown, shown.contains("if (nm.activeNotifications.any { it.tag == tag && it.id == nId }) return"))
        assertTrue("the time to look for", shown.contains(".setWhen(email.sentAt)"))
        assertTrue(shown, shown.contains(".setDeleteIntent(answer(me.proton.sync.calendar.UnsureEmailReceiver.ACTION_WAS_SENT))"))
        assertTrue(shown, shown.contains("answer(me.proton.sync.calendar.UnsureEmailReceiver.ACTION_SEND_AGAIN) ).setAuthenticationRequired(true)"))
        assertTrue(File("src/main/AndroidManifest.xml").readText().contains("android:name=\".calendar.UnsureEmailReceiver\"\n            android:exported=\"false\""))
        // A removed account's go, and a renamed one's are asked under its new name.
        assertEquals(3, source("ProtonSyncApp.kt").split("SyncNotificationHelper.retainUnsureEmailPrompts(this, ").size)
    }
}
