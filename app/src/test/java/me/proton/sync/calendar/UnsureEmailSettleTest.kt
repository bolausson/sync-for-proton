package me.proton.sync.calendar

import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B-126: what a later sync makes of the emails whose sending was not known, run on the preferences (UnsureEmailSettle). */
class UnsureEmailSettleTest {

    private val ann = "ann@example.test"
    private val ben = "ben@example.test"
    private val cat = "cat@example.test"
    private val minute = 60_000L
    private val sentAt = 1_800_000_000_000L

    /** One phone: its preferences, Proton's answers about drafts, and what the settling did. */
    private inner class Phone {
        val prefs = FakePrefs()
        val answers = HashMap<String, UnsureEmails.Answer?>()
        var now = sentAt + 5 * minute
        var row: Long? = 7
        val edited = ArrayList<Long>()
        val deleted = ArrayList<String>()
        val named = ArrayList<String>()
        var asked = emptyList<String>()

        fun settle(mayMail: Boolean = true) {
            edited.clear(); deleted.clear(); named.clear()
            asked = UnsureEmailSettle(prefs, "bob", { now }, { row }, { answers[it] }, { deleted += it }, { edited += it }, { named += it.title }, { }).run(mayMail).map { it.draftId }
        }

        fun note(email: UnsureEmail) {
            UnsureEmailStore.update(prefs, "bob") { it + email }
            UnsureEmailStore.countAsReached(prefs, email)
        }

        fun records(list: Set<String>?, sent: Set<String> = emptySet(), failed: Set<String> = emptySet(), pending: Set<String> = emptySet()) =
            UnsureEmailStore.write(prefs, "event", UnsureEmails.Records(list, sent, failed, pending, emptySet()), settled = false)

        val waiting get() = UnsureEmailStore.read(prefs, "bob").map { it.draftId }
        val queue get() = PendingCancellationStore.read(prefs, "bob").flatMap { it.recipients }.map { it.email }.toSet()
        val tries get() = prefs.getInt("invite_retry_count_event", 0)

        /** Whom the event's next upload mails, its guests [current], those of them Proton lists [onProton]. */
        fun next(current: Set<String> = setOf(ann, ben), onProton: Set<String> = current): InviteRecipients {
            val r = UnsureEmailStore.records(prefs, "event")
            return planInviteRecipients(
                previous = r.list, current = current, own = emptySet(), prevSent = r.sent, prevFailed = r.failed, sendInvites = true, sendUpdates = true,
                sendCancellations = true, sharedChanged = false, onServer = onProton, pending = r.pending, previousFromProton = !prefs.contains("invite_sent_event")
            )
        }
    }

    private fun email(id: String, kind: String = UnsureEmail.INVITATION, to: Set<String> = setOf(ann, ben), at: Long = sentAt, tries: Int = 1) =
        UnsureEmail(id, kind, if (kind == UnsureEmail.CANCELLATION) null else "event", "uid", null, "Lunch", to, emptySet(), at, tries = tries,
            cancellation = if (kind == UnsureEmail.CANCELLATION) cancellation(to) else null)

    private fun cancellation(to: Set<String>) = PendingCancellation(
        "uid", null, null, "Lunch", null, sentAt, sentAt, "UTC", false, 1, "me@example.test", null, to.map { PendingRecipient(it, null) }, true, 0, 0, 0
    )

    @Test
    fun `sent, not sent, gone and no answer`() {
        fun phone(answer: UnsureEmails.Answer?) = Phone().apply { records(setOf(ann, ben), failed = setOf(ann, ben)); note(email("a")); answers["a"] = answer; settle() }
        with(phone(UnsureEmails.Answer.SENT)) {
            assertTrue(next().isEmpty)
            assertEquals(emptyList<String>(), waiting + asked + deleted)
        }
        with(phone(UnsureEmails.Answer.NOT_SENT)) {
            assertEquals("this run's upload invites them", setOf(ann, ben), next().invitees)
            assertEquals(listOf(7L), edited)
            assertEquals(listOf("a"), deleted)
            assertEquals(1, tries)
        }
        with(phone(UnsureEmails.Answer.GONE)) {
            assertTrue(next().isEmpty)
            assertEquals(listOf("a"), asked)
            assertEquals("asked again after a restart", listOf("a"), apply { settle() }.asked)
        }
        with(phone(null)) {
            assertTrue(next().isEmpty)
            assertEquals(listOf("a"), waiting)
            assertEquals(emptyList<String>(), asked)
        }
    }

    @Test
    fun `a guest added to an event of Proton web is not invited twice when the app ends right after`() {
        // Such an event has neither of the app's own records, only who is about to be invited.
        val phone = Phone()
        phone.prefs.edit().putStringSet("invite_pending_event", setOf(cat)).commit()
        UnsureEmailStore.update(phone.prefs, "bob") { it + email("a", to = setOf(cat)) }
        phone.answers["a"] = UnsureEmails.Answer.SENT
        phone.settle()
        assertTrue(phone.next(setOf(ann, cat)).isEmpty)
    }

    @Test
    fun `in a full re-sync's run guests count as reached, and nobody is asked or mailed`() {
        val phone = Phone()
        phone.records(setOf(ann, ben), failed = setOf(ann, ben))
        // The app ended between the note and the records.
        UnsureEmailStore.update(phone.prefs, "bob") { it + email("a") }
        phone.answers["a"] = UnsureEmails.Answer.NOT_SENT
        PendingCancellationStore.update(phone.prefs, "bob") { it + PendingCancellations.firstFailure(cancellation(setOf(cat)), sentAt) }
        UnsureEmailStore.update(phone.prefs, "bob") { it + email("c", UnsureEmail.CANCELLATION, setOf(cat)) }
        phone.settle(mayMail = false)
        assertTrue(phone.next().isEmpty)
        assertEquals("nor by the queue", emptySet<String>(), phone.queue)
        assertEquals(listOf("a", "c"), phone.waiting)
        assertEquals(emptyList<Long>(), phone.edited)
    }

    @Test
    fun `the emails of one run are one try, and after three the event is named`() {
        val phone = Phone()
        phone.records(setOf(ann, ben, cat), sent = setOf(ann, ben, cat))
        phone.note(email("a", to = setOf(cat)))
        phone.note(email("b", UnsureEmail.UPDATE, setOf(ann, ben), at = sentAt + 1))
        phone.answers["a"] = UnsureEmails.Answer.NOT_SENT
        phone.answers["b"] = UnsureEmails.Answer.NOT_SENT
        phone.settle()
        assertEquals(1, phone.tries)
        assertEquals(setOf(cat), phone.next(setOf(ann, ben, cat)).invitees)
        assertEquals(setOf(ann, ben), phone.next(setOf(ann, ben, cat)).updatees)
        phone.note(email("c", tries = 2)); phone.answers["c"] = UnsureEmails.Answer.NOT_SENT; phone.settle()
        assertEquals(2, phone.tries)
        phone.note(email("d", tries = 3)); phone.answers["d"] = UnsureEmails.Answer.NOT_SENT; phone.settle()
        assertEquals(listOf("Lunch"), phone.named)
        assertEquals(0, phone.tries)
        assertEquals("given up: not in this run", emptyList<Long>(), phone.edited)
    }

    @Test
    fun `of two emails about one event the later one decides`() {
        fun phone(first: UnsureEmails.Answer?, second: UnsureEmails.Answer?) = Phone().apply {
            records(setOf(ann, ben), failed = setOf(ann, ben))
            note(email("a")); note(email("b", UnsureEmail.UPDATE, at = sentAt + 1)); answers["a"] = first; answers["b"] = second; settle()
        }
        val (SENT, NOT_SENT, GONE, NONE) = UnsureEmails.Answer.entries
        // The update may have arrived: the invitation before it does not go again by itself.
        for (second in listOf(SENT, GONE, NONE)) assertTrue("$second", phone(NOT_SENT, second).next().isEmpty)
        assertEquals("one question", listOf("b"), phone(GONE, GONE).asked)
        // Neither went: they never had the event, so an invitation.
        assertEquals(setOf(ann, ben), phone(NOT_SENT, NOT_SENT).next().invitees)
        val later = phone(NOT_SENT, NONE)
        later.answers["b"] = NOT_SENT
        later.settle()
        assertEquals(setOf(ann, ben), later.next().invitees)
        assertEquals("an update", setOf(ann, ben), phone(SENT, NOT_SENT).next().updatees)
    }

    /** Through 2.3.1 nobody but the log heard of it, while the guests still had the event (2.3.2, B-048). */
    @Test
    fun `a cancellation that had its last try names its event`() {
        val phone = Phone()
        phone.note(email("c", UnsureEmail.CANCELLATION).let { it.copy(cancellation = it.cancellation!!.copy(createdAt = sentAt, attempts = PendingCancellations.MAX_ATTEMPTS - 1)) })
        phone.answers["c"] = UnsureEmails.Answer.NOT_SENT
        phone.settle()
        assertEquals(listOf("Lunch"), phone.named)
        assertTrue(phone.queue.isEmpty() && phone.waiting.isEmpty())
    }

    @Test
    fun `a cancellation goes again through the queue, but not to guests who never had the invitation`() {
        val phone = Phone()
        phone.row = null
        phone.note(email("c", UnsureEmail.CANCELLATION))
        phone.answers["c"] = UnsureEmails.Answer.NOT_SENT
        phone.settle()
        assertEquals(setOf(ann, ben), phone.queue)
        val never = Phone()
        never.records(setOf(ann, ben), failed = setOf(ann, ben))
        never.note(email("a"))
        never.note(email("c", UnsureEmail.CANCELLATION, at = sentAt + 1))
        never.answers["a"] = UnsureEmails.Answer.NOT_SENT
        never.answers["c"] = UnsureEmails.Answer.NOT_SENT
        never.settle()
        assertEquals(emptySet<String>(), never.queue)
    }

    @Test
    fun `an event deleted before its invitation got out is not called off for guests who never heard of it (second review)`() {
        // Its cancellation failed and waits in the queue, or is not known either.
        for (queued in listOf(true, false)) {
            val phone = Phone()
            phone.records(setOf(ann, ben), failed = setOf(ann, ben))
            phone.note(email("a"))
            if (queued) PendingCancellationStore.update(phone.prefs, "bob") { it + PendingCancellations.firstFailure(cancellation(setOf(ann, ben)), sentAt) }
            else phone.note(email("c", UnsureEmail.CANCELLATION, at = sentAt + 1))
            phone.answers["c"] = UnsureEmails.Answer.NONE
            phone.row = null
            phone.answers["a"] = UnsureEmails.Answer.NOT_SENT
            phone.settle()
            assertEquals("$queued", emptySet<String>(), phone.queue)
            assertEquals("$queued", emptyList<String>(), phone.waiting)
        }
        // But one another email of the event may have reached hears of its end.
        val phone = Phone()
        phone.records(setOf(ann, ben), failed = setOf(ann, ben))
        phone.note(email("a"))
        phone.note(email("b", UnsureEmail.UPDATE, setOf(ann), at = sentAt - 1))
        phone.note(email("c", UnsureEmail.CANCELLATION, at = sentAt + 1))
        phone.answers["a"] = UnsureEmails.Answer.NOT_SENT
        phone.answers["b"] = UnsureEmails.Answer.NONE
        phone.answers["c"] = UnsureEmails.Answer.NONE
        phone.settle()
        assertEquals(setOf(ann), UnsureEmailStore.read(phone.prefs, "bob").single { it.draftId == "c" }.recipients)
    }

    @Test
    fun `Send again beside a later email that is not known either (second review)`() {
        fun phone(later: UnsureEmails.Answer) = Phone().apply {
            records(setOf(ann, ben), failed = setOf(ann, ben))
            note(email("a")); answers["a"] = UnsureEmails.Answer.GONE; settle()
            note(email("b", UnsureEmail.UPDATE, at = now)); answers["b"] = later
            assertTrue(UnsureEmailReceiver.answered(prefs, "bob", "a", again = true))
            now += 5 * minute; settle()
        }
        // The later one says all the first did: it alone is asked about, sent again, or was sent.
        with(phone(UnsureEmails.Answer.NONE)) {
            assertTrue(next().isEmpty)
            assertEquals(listOf("b"), waiting)
        }
        assertEquals(setOf(ann, ben), phone(UnsureEmails.Answer.NOT_SENT).next().let { it.invitees + it.updatees })
        assertTrue(phone(UnsureEmails.Answer.SENT).next().isEmpty)
        // One before it goes with it: one email, one question less.
        val two = Phone()
        two.records(setOf(ann, ben), failed = setOf(ann, ben))
        two.note(email("a")); two.note(email("b", UnsureEmail.UPDATE, setOf(ann), at = sentAt + 1))
        two.answers["a"] = UnsureEmails.Answer.GONE; two.answers["b"] = UnsureEmails.Answer.GONE; two.settle()
        assertEquals(listOf("b", "a"), two.asked.sortedDescending())
        UnsureEmailReceiver.answered(two.prefs, "bob", "b", again = true); two.settle()
        assertEquals(setOf(ann), two.next().updatees)
        assertEquals("Ben alone", setOf(ben), UnsureEmailStore.read(two.prefs, "bob").single().recipients)
    }

    @Test
    fun `what was sent ends the count, the earlier notes, and a guest not in the later one is not covered`() {
        val phone = Phone()
        phone.records(setOf(ann, ben, cat), sent = setOf(ann, ben, cat))
        phone.prefs.edit().putInt("invite_retry_count_event", 2).commit()
        phone.note(email("a")); phone.answers["a"] = UnsureEmails.Answer.SENT; phone.settle()
        assertEquals(0, phone.tries)
        phone.prefs.edit().putInt("invite_retry_count_event", 2).commit()
        phone.note(email("g")); phone.answers["g"] = UnsureEmails.Answer.GONE; phone.row = null; phone.settle()
        assertEquals("nor one of an event that is gone", 0, phone.tries)
        phone.row = 7
        // Known not to have gone to Ann and Ben; the later one went to Ann and Cat, who has the event: an update still.
        phone.note(email("i")); phone.note(email("u", UnsureEmail.UPDATE, setOf(ann, cat), at = sentAt + 1))
        phone.answers["i"] = UnsureEmails.Answer.NOT_SENT; phone.answers["u"] = UnsureEmails.Answer.NONE; phone.settle()
        assertEquals(UnsureEmail.UPDATE, UnsureEmailStore.read(phone.prefs, "bob").single().kind)
        assertEquals(setOf(ben), phone.next(setOf(ann, ben, cat)).invitees)
        // Dismissed: it was sent, so an earlier one to the same guests is no question any more.
        val asked = Phone()
        asked.note(email("x", to = setOf(ann))); asked.note(email("y", UnsureEmail.UPDATE, setOf(ann, ben), at = sentAt + 1))
        UnsureEmailReceiver.answered(asked.prefs, "bob", "y", again = false)
        assertEquals(emptyList<String>(), asked.waiting)
    }

    @Test
    fun `an event that is gone asks nothing and sends nothing`() {
        for (answer in listOf(UnsureEmails.Answer.NOT_SENT, UnsureEmails.Answer.GONE)) {
            val phone = Phone()
            phone.row = null
            phone.note(email("a"))
            phone.answers["a"] = answer
            phone.settle()
            assertEquals("$answer", emptyList<Any>(), phone.waiting + phone.asked + phone.edited + phone.named)
            assertEquals("no records of an event that is gone", 0, phone.prefs.all.keys.count { it.startsWith("invite_") })
        }
    }

    @Test
    fun `the user's answer`() {
        fun phone() = Phone().apply { records(setOf(ann, ben), failed = setOf(ann, ben)); note(email("a")); answers["a"] = UnsureEmails.Answer.GONE; settle() }
        with(phone()) {
            assertTrue(UnsureEmailReceiver.answered(prefs, "bob", "a", again = true))
            assertTrue("a second tap", UnsureEmailReceiver.answered(prefs, "bob", "a", again = true))
            assertFalse("nor swiped away after it", UnsureEmailReceiver.answered(prefs, "bob", "a", again = false))
            settle(mayMail = false)
            assertEquals("waits for the re-sync's end", listOf("a"), waiting)
            settle()
            assertEquals(setOf(ann, ben), next().invitees)
            assertEquals(1, tries)
            assertEquals(listOf(7L), edited)
            assertEquals(emptyList<String>(), waiting + asked)
        }
        with(phone()) {
            prefs.edit().putInt("invite_retry_count_event", 2).commit()
            assertFalse(UnsureEmailReceiver.answered(prefs, "bob", "a", again = false))
            settle()
            assertTrue(next().isEmpty)
            assertEquals("nothing left that names it later", 0, tries)
        }
        with(phone()) {
            // It turned up after all: Proton's word counts.
            UnsureEmailReceiver.answered(prefs, "bob", "a", again = true)
            answers["a"] = UnsureEmails.Answer.SENT
            settle()
            assertTrue(next().isEmpty)
        }
    }

    @Test
    fun `the note goes last but for the draft, so nothing is lost where the app ends in between`() {
        val phone = Phone()
        phone.records(setOf(ann, ben), failed = setOf(ann, ben))
        phone.note(email("a"))
        var noteAtMark = false
        var noteAtDelete = true
        UnsureEmailSettle(
            phone.prefs, "bob", { phone.now }, { 7 }, { UnsureEmails.Answer.NOT_SENT }, { noteAtDelete = phone.waiting.isNotEmpty() },
            { noteAtMark = phone.waiting == listOf("a") }, { }, { }
        ).run(mayMail = true)
        assertTrue(noteAtMark)
        assertFalse(noteAtDelete)
    }

    @Test
    fun `a guest taken off and put back before the next sync is invited, and web's change of the guests stands (second review)`() {
        val phone = Phone()
        phone.records(setOf(ann, ben), sent = setOf(ann, ben))
        phone.note(UnsureEmail("c", UnsureEmail.CANCELLATION, "event", "uid", null, "Lunch", setOf(ann), emptySet(), sentAt, cancellation = cancellation(setOf(ann))))
        assertEquals(setOf(ann), phone.next(setOf(ann, ben), onProton = setOf(ben)).invitees)
        // An email counts once, as it is noted: Ben was taken off in web since, and is new when he is put back on the phone.
        val web = Phone()
        web.records(setOf(ann, ben), failed = setOf(ann, ben))
        web.note(email("a")); UnsureEmailStore.counted(web.prefs, "bob", "a")
        web.records(setOf(ann), sent = setOf(ann))
        web.answers["a"] = UnsureEmails.Answer.NONE
        web.settle()
        assertEquals(setOf(ben), web.next(setOf(ann, ben), onProton = setOf(ann)).invitees)
    }

    @Test
    fun `what an update owed its guests goes with each email's note`() {
        val prefs = FakePrefs()
        prefs.edit().putStringSet("invite_owed_event", setOf("Ann@example.test", ben)).putStringSet("invite_removed_event", setOf(cat)).commit()
        UnsureEmailStore.owedNoLonger(prefs, email("a", UnsureEmail.UPDATE, setOf(ann)))
        assertEquals(setOf(ben), prefs.getStringSet("invite_owed_event", null))
        assertEquals(setOf(cat), prefs.getStringSet("invite_removed_event", null))
    }
}
