package me.proton.sync.calendar

import com.google.gson.Gson
import me.proton.sync.api.models.CalendarEventDetail
import me.proton.sync.api.models.EventPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * An update whose answer was lost, the connection cut after Proton took it, is recognised at the next sync (SentUpdate,
 * 2.2.10, round 11): no question which version to keep, a later edit still goes up, and its guests get the update once.
 * Through round 10 the event read as changed on both sides, and "Keep Proton's" there mailed nobody. Made-up values only.
 */
class SentUpdateTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val ME = "me@example.com"
        const val ANNA = "anna@example.org"
        const val BEN = "ben@example.org"
        const val CARLA = "carla@example.org"
        val OWN = setOf(ME)
        const val SIGNED = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:made-up\r\nDTSTAMP:20261221T100000Z\r\nSEQUENCE:1\r\nEND:VEVENT\r\nEND:VCALENDAR"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    private fun parts(signed: String = SIGNED, encrypted: String = "c2VhbGVkLWJ5dGVz") = listOf(
        EventPart(type = 2, data = signed, signature = "-----SIG A-----", memberId = null, author = null),
        EventPart(type = 3, data = encrypted, signature = "-----SIG B-----", memberId = null, author = null)
    )

    /** Proton's copy of the event as its GET answers: the parts as stored, with Proton's own fields beside them. */
    private fun protonCopy(parts: List<EventPart>): CalendarEventDetail = Gson().fromJson(
        Gson().toJson(
            mapOf(
                "ID" to "made-up-event", "LastEditTime" to 1_766_300_500,
                "SharedEvents" to parts.map { mapOf("Type" to it.type, "Data" to it.data, "Signature" to it.signature, "MemberID" to "member", "Author" to ME) }
            )
        ),
        CalendarEventDetail::class.java
    )

    // ---- The digest ---------------------------------------------------------------------------------------------------------

    @Test
    fun `Proton's copy of an update is recognised by the parts it carried`() {
        val sent = SentUpdate.adding(null, SentUpdate.digestOf(parts())!!)
        assertTrue(SentUpdate.isCopyOf(sent, protonCopy(parts())))
        // In any order, and however the lines of the encrypted part are broken.
        assertTrue(SentUpdate.isCopyOf(sent, protonCopy(parts(encrypted = "c2VhbGVk\nLWJ5dGVz\n").reversed())))
        // Proton web edited the title since: the signed part may be the very same text, its bytes never are.
        assertFalse(SentUpdate.isCopyOf(sent, protonCopy(parts(encrypted = "b3RoZXItYnl0ZXM="))))
        // Or the times.
        assertFalse(SentUpdate.isCopyOf(sent, protonCopy(parts(signed = SIGNED.replace("SEQUENCE:1", "SEQUENCE:2")))))
        // Nothing sent, or nothing to compare.
        assertFalse(SentUpdate.isCopyOf(null, protonCopy(parts())))
        assertFalse(SentUpdate.isCopyOf(sent, protonCopy(emptyList())))
        assertNull(SentUpdate.digestOf(null))
        assertNull(SentUpdate.digestOf(emptyList()))
    }

    @Test
    fun `any of the latest updates without an answer may be the one Proton has`() {
        // The first reached Proton, the next attempts did not: its copy is the first one's.
        var sent: String? = null
        val attempts = (1..4).map { parts(encrypted = "YXR0ZW1wdC0$it") }
        for (attempt in attempts) sent = SentUpdate.adding(sent, SentUpdate.digestOf(attempt)!!)
        assertEquals(4, SentUpdate.countOf(sent))
        for (attempt in attempts) assertTrue(SentUpdate.isCopyOf(sent, protonCopy(attempt)))
        // Kept to the latest four, one sent again moves to the end.
        sent = SentUpdate.adding(sent, SentUpdate.digestOf(attempts[0])!!)
        assertEquals(4, SentUpdate.countOf(sent))
        sent = SentUpdate.adding(sent, SentUpdate.digestOf(parts(encrypted = "ZmlmdGg="))!!)
        assertEquals(4, SentUpdate.countOf(sent))
        assertTrue(SentUpdate.isCopyOf(sent, protonCopy(attempts[0])))
        assertFalse("the oldest goes", SentUpdate.isCopyOf(sent, protonCopy(attempts[1])))
        assertEquals(0, SentUpdate.countOf(null))
        assertFalse("ids and hashes only", sent.contains("made-up"))
    }

    // ---- The next sync ----------------------------------------------------------------------------------------------------

    private fun shared(title: String): List<String?> =
        listOf(title, null, null, "1766300400000", "1766304000000", null, "0", null, null, null, "Europe/Berlin", "1", "0")

    @Test
    fun `the next sync asks nothing, sends a later edit too, and settles the event by its answer`() {
        val recorded = EventConflictGuard.fingerprintOf(shared("Made-up title"))
        val read = EventAsRead(shared("Edited on the phone"))
        val sent = SentUpdate.adding(null, SentUpdate.digestOf(parts())!!)
        val copy = protonCopy(parts())
        // The answer was lost: the row is still marked, the record still the old one, and Proton's copy is newer. Told by
        // the shared fields alone that is a collision, about one and the same edit.
        assertEquals(EventConflictGuard.Resolution.CONFLICT, EventConflictGuard.classify(recorded, read.fingerprint))
        assertTrue(UpdateCache.newerOnProton(copy.changeTime, recorded = 1_766_300_400))
        assertTrue("so the digest decides first", SentUpdate.isCopyOf(sent, copy))
        // An edit undone meanwhile reads as none against the old record, and Proton's version was written over it.
        assertEquals(EventConflictGuard.Resolution.PERSONAL_ONLY, EventConflictGuard.classify(recorded, EventConflictGuard.fingerprintOf(shared("Made-up title"))))
        // A change somebody else made to Proton's copy since is a collision as ever.
        assertFalse(SentUpdate.isCopyOf(sent, protonCopy(parts(encrypted = "b3RoZXItYnl0ZXM="))))
        // The update that goes up once more, with whatever the phone holds by now, counts from Proton's SEQUENCE.
        assertEquals(1, UpdateCache.sequenceBase(stored = 0, server = 1))
        val later = EventAsRead(shared("Edited once more"))
        assertNotEquals(recorded, later.fingerprint)
    }

    // ---- Its guests' emails ---------------------------------------------------------------------------------------------------

    /** One update's plan with every email switch on; [server] the guests Proton lists before it. */
    private fun plan(
        previous: Set<String>, current: Set<String>, server: Set<String>, sharedChanged: Boolean,
        pending: Set<String> = emptySet(), owed: InviteRecipients = InviteRecipients.NONE, sendInvites: Boolean = true
    ) = planInviteRecipients(
        previous = previous, current = current, own = OWN, prevSent = previous, prevFailed = emptySet(),
        sendInvites = sendInvites, sendUpdates = true, sendCancellations = true, sharedChanged = sharedChanged,
        onServer = server intersect current, pending = pending, recordedOnServer = (previous - current) intersect server,
        owedUpdates = owed.updatees, owedCancellations = owed.removed
    )

    @Test
    fun `a guest the lost update removed gets the cancellation with the next one, the others the update`() {
        val lost = plan(previous = setOf(ANNA, BEN), current = setOf(ANNA), server = setOf(ANNA, BEN), sharedChanged = false)
        assertEquals(setOf(BEN), lost.removed)
        assertEquals(setOf(ANNA), lost.updatees)
        // Proton took it: Ben is not listed any more, which alone reads as removed in Proton web, whose client told him.
        val untold = plan(previous = setOf(ANNA, BEN), current = setOf(ANNA), server = setOf(ANNA), sharedChanged = false)
        assertTrue(untold.isEmpty)
        val next = plan(previous = setOf(ANNA, BEN), current = setOf(ANNA), server = setOf(ANNA), sharedChanged = false, owed = lost)
        assertEquals(setOf(BEN), next.removed)
        assertEquals(setOf(ANNA), next.updatees)
        // Back on the list meanwhile: no cancellation, he still has the event and gets the update.
        val back = plan(previous = setOf(ANNA, BEN), current = setOf(ANNA, BEN), server = setOf(ANNA), sharedChanged = false, owed = lost)
        assertEquals(emptySet<String>(), back.removed)
        assertEquals(setOf(ANNA), back.updatees)
    }

    @Test
    fun `a guest the lost update added is invited with the next one, and the others told`() {
        val lost = plan(previous = setOf(ANNA), current = setOf(ANNA, CARLA), server = setOf(ANNA), sharedChanged = false)
        assertEquals(setOf(CARLA), lost.invitees)
        assertEquals(setOf(ANNA), lost.updatees)
        // Kept as pending since 1.10.69, so not taken for a guest Proton's own client invited.
        val next = plan(previous = setOf(ANNA), current = setOf(ANNA, CARLA), server = setOf(ANNA, CARLA), sharedChanged = false, pending = setOf(CARLA), owed = lost)
        assertEquals(setOf(CARLA), next.invitees)
        assertEquals(setOf(ANNA), next.updatees)
        // With the invitations switch off nobody is pending, and nothing told that the list had changed.
        val quiet = plan(previous = setOf(ANNA), current = setOf(ANNA, CARLA), server = setOf(ANNA), sharedChanged = false, sendInvites = false)
        assertEquals(setOf(ANNA), quiet.updatees)
        assertTrue(plan(previous = setOf(ANNA), current = setOf(ANNA, CARLA), server = setOf(ANNA, CARLA), sharedChanged = false, sendInvites = false).isEmpty)
        val told = plan(previous = setOf(ANNA), current = setOf(ANNA, CARLA), server = setOf(ANNA, CARLA), sharedChanged = false, owed = quiet, sendInvites = false)
        assertEquals(setOf(ANNA), told.updatees)
    }

    @Test
    fun `an event that comes down new owes nobody an email (review finding K3-2)`() {
        val sent = SentUpdate.adding(null, SentUpdate.digestOf(parts())!!)
        val mine = protonCopy(parts())
        val theirs = protonCopy(parts(encrypted = "b3RoZXItYnl0ZXM="))
        // The title changed on the phone, the update did not get through, and the full re-sync from Proton to the phone dropped
        // the change with the event's record: it comes down as any new event. The note about the guests was still there, and
        // the next edit, of a reminder alone, mailed them all.
        assertTrue(SentUpdate.endsOwed(mapped = false, sent = null, mine))
        // A record that names no unanswered update: Proton acknowledged the last one, whose emails may not have gone out yet.
        assertFalse(SentUpdate.endsOwed(mapped = true, sent = null, mine))
        // One without an answer: its guests are owed while Proton's copy is that update, and not once it is somebody else's.
        assertFalse(SentUpdate.endsOwed(mapped = true, sent, mine))
        assertTrue(SentUpdate.endsOwed(mapped = true, sent, theirs))
    }

    @Test
    fun `an update that could not be prepared leaves nobody owed an email`() {
        // The title changed, the update never got ready; the title put back, only a reminder goes up then.
        val failed = plan(previous = setOf(ANNA), current = setOf(ANNA), server = setOf(ANNA), sharedChanged = true)
        assertEquals(setOf(ANNA), failed.updatees)
        fun reminder(owed: InviteRecipients) = plan(previous = setOf(ANNA), current = setOf(ANNA), server = setOf(ANNA), sharedChanged = false, owed = owed)
        // Kept when the plan was made, she was mailed an update about nothing (review finding R11-REV-7).
        assertEquals(setOf(ANNA), reminder(owed = failed).updatees)
        assertTrue(reminder(owed = InviteRecipients.NONE).isEmpty)
    }

    @Test
    fun `each guest is told once, by the first update Proton acknowledged`() {
        val lost = plan(previous = setOf(ANNA, BEN), current = setOf(ANNA, BEN), server = setOf(ANNA, BEN), sharedChanged = true)
        assertEquals(setOf(ANNA, BEN), lost.updatees)
        // The next update: the same edit against the old record, told once although it is owed as well.
        val next = plan(previous = setOf(ANNA, BEN), current = setOf(ANNA, BEN), server = setOf(ANNA, BEN), sharedChanged = true, owed = lost)
        assertEquals(setOf(ANNA, BEN), next.updatees)
        assertEquals(emptySet<String>(), next.invitees + next.removed)
        // Acknowledged, nobody is owed any more: a reminder changed after it mails nobody.
        val reminder = plan(previous = setOf(ANNA, BEN), current = setOf(ANNA, BEN), server = setOf(ANNA, BEN), sharedChanged = false)
        assertTrue(reminder.isEmpty)
        // An update that was to tell nobody (a reminder, its answer lost) leaves nobody owed.
        val silent = plan(previous = setOf(ANNA), current = setOf(ANNA), server = setOf(ANNA), sharedChanged = false, owed = reminder)
        assertTrue(silent.isEmpty)
        // Switched off, the updates stay unsent whoever is owed one.
        assertTrue(
            planInviteRecipients(
                previous = setOf(ANNA, BEN), current = setOf(ANNA), own = OWN, prevSent = emptySet(), prevFailed = emptySet(),
                sendInvites = false, sendUpdates = false, sendCancellations = false, sharedChanged = true, onServer = setOf(ANNA),
                recordedOnServer = emptySet(), owedUpdates = setOf(ANNA), owedCancellations = setOf(BEN)
            ).isEmpty
        )
    }

    // ---- An event deleted on the phone, whose guests hear of it once ----------------------------------------------------------

    /** What becomes of the phone's request to delete an event: [arrives], whether Proton gets it, and what comes back. */
    private sealed interface Attempt {
        /** No answer: [arrives] false when Proton never got it although it went out. */
        class Lost(val arrives: Boolean) : Attempt
        object NoConnection : Attempt
        object Taken : Attempt
        /** Refused inside a 200 ([http] 200) or over HTTP, or turned away; [first]: an attempt before it, without an answer. */
        class Kept(val http: Int, val code: Int?, val first: Lost? = null) : Attempt
        /** An attempt without an answer, repeated by OkHttp in the same call, which Proton takes or finds done. */
        class Repeated(val first: Lost) : Attempt
        /** A server error; [taken]: Proton had deleted the event before it failed. */
        class ServerError(val taken: Boolean) : Attempt
    }

    /**
     * An own event with one guest, deleted on the phone: Proton, another client of the account's, and the phone's syncs as the
     * adapter runs them ([sync]: vanishedEvents, noteDeletionSent, deletionThrew, settleDeleteResponse), with the real rules.
     * [gone]: the status and Code Proton answers the deletion of an event it no longer has with, by default the operation's own
     * 2501 inside a 200.
     */
    private class DeletedEvent(private val gone: Pair<Int, Int?> = 200 to 2501) {
        private var onProton = true
        private var note: String? = null
        /** How often the calendar changed on Proton, and that number as the phone's last list of it saw it (its cursor). */
        private var changes = 0
        private var cursor = -1
        /** The deleted row and its mapping are on the phone. */
        var waiting = true
            private set
        /** The cancellations the guest got, from this phone and from other clients. */
        var mails = 0
            private set
        /** The deletions this phone sent, and its lists of the calendar, each a download of it. */
        var requests = 0
            private set
        var lists = 0
            private set

        private fun leavesProton() {
            if (onProton) changes++
            onProton = false
        }

        /** Deleted in Proton web, whose client mails the cancellation. */
        fun deletedElsewhere(): DeletedEvent = also {
            assertTrue(onProton)
            leavesProton()
            mails++
        }

        /**
         * One sync. [listed]: whether it lists the calendar: once something changed there since its last list, or for a tap on Sync
         * now; else it takes the calendar's unchanged-skip.
         */
        fun sync(attempt: Attempt, listed: Boolean = cursor != changes): DeletedEvent = also {
            if (!waiting) return@also
            val notes = CalendarRunNotes()
            if (listed) {
                lists++
                cursor = changes
                notes.listed(CAL, covered = null, onProton = if (onProton) setOf(EVENT) else emptySet(), fetched = emptyList())
                if (onProton && SentUpdate.isDeletion(note)) note = null
                if (!onProton && !SentUpdate.isDeletion(note)) {
                    waiting = false
                    return@also
                }
            } else notes.unchanged(CAL, givenUp = emptySet(), whole = true)
            val before = note
            note = SentUpdate.DELETION
            requests++
            when (attempt) {
                is Attempt.Lost -> {
                    if (attempt.arrives) leavesProton()
                    threw(java.net.SocketTimeoutException("timeout"), before)
                }
                Attempt.NoConnection -> threw(java.net.UnknownHostException("no address"), before)
                Attempt.Taken -> taken(notes, before, repeated = false)
                is Attempt.Repeated -> {
                    if (attempt.first.arrives) leavesProton()
                    taken(notes, before, repeated = true)
                }
                is Attempt.Kept -> {
                    if (attempt.first?.arrives == true) leavesProton()
                    answered(notes, before, attempt.http, attempt.code, repeated = attempt.first != null)
                }
                is Attempt.ServerError -> {
                    if (attempt.taken) leavesProton()
                    answered(notes, before, 502, null, repeated = false)
                }
            }
        }

        fun syncs(n: Int, attempt: Attempt): DeletedEvent = also { repeat(n) { sync(attempt) } }

        private fun threw(e: Exception, before: String?) {
            if (DefaultCalendarChoices.nothingSent(e)) note = before
        }

        /** Proton looks at the operation: it deletes the event, or no longer has it. */
        private fun taken(notes: CalendarRunNotes, before: String?, repeated: Boolean) {
            val (http, code) = if (onProton) 200 to 1000 else gone
            leavesProton()
            answered(notes, before, http, code, repeated)
        }

        /** What the upload makes of Proton's answer: the event's records go, or what is kept of the deletion is settled. */
        private fun answered(notes: CalendarRunNotes, before: String?, http: Int, code: Int?, repeated: Boolean) {
            val listed = notes.onProton(CAL, EVENT)
            val op = deletionResult(http, mapOf("Responses" to listOf(mapOf("Index" to 0, "Response" to mapOf("Code" to code)))), code, listed)
            val verdict = op?.let { deleteOpVerdict(it.code, it.error) }
            if (verdict == DeleteOpVerdict.DELETED || verdict == DeleteOpVerdict.ALREADY_GONE) {
                if (SentUpdate.deletedHere(verdict, before, repeated)) mails++
                waiting = false
                return
            }
            note = SentUpdate.afterKept(before, http, code, repeated)
            if (op == null && SentUpdate.needsList(note, http, code, listed)) cursor = -1
        }

        private companion object {
            const val CAL = "made-up-calendar"
            const val EVENT = "made-up-event"
        }
    }

    /** The guest got one cancellation, and nothing of the event is left on the phone. */
    private fun toldOnce(event: DeletedEvent) {
        assertEquals(1, event.mails)
        assertFalse(event.waiting)
    }

    @Test
    fun `the guest hears once of a deletion whose answer was lost`() {
        toldOnce(DeletedEvent().sync(Attempt.Taken))
        // The answer lost at one sync, the event found gone at the next.
        toldOnce(DeletedEvent().sync(Attempt.Lost(arrives = true)).sync(Attempt.Taken))
        toldOnce(DeletedEvent().sync(Attempt.Lost(arrives = true)).sync(Attempt.Lost(arrives = true)).sync(Attempt.Taken))
        toldOnce(DeletedEvent().sync(Attempt.ServerError(taken = true)).sync(Attempt.Taken))
        // Lost and repeated within one call, on a connection that broke (review finding R11-REV-1).
        toldOnce(DeletedEvent().sync(Attempt.Repeated(Attempt.Lost(arrives = true))))
        toldOnce(DeletedEvent().sync(Attempt.Repeated(Attempt.Lost(arrives = false))))
        // It never got there: the next sync deletes the event.
        toldOnce(DeletedEvent().sync(Attempt.Lost(arrives = false)).sync(Attempt.Taken))
        toldOnce(DeletedEvent().sync(Attempt.NoConnection).sync(Attempt.Taken))
    }

    @Test
    fun `the guest hears once of an event this phone could not delete and another device did`() {
        // Refused at three syncs, for good: deleted in Proton web then, whose client told the guest (review finding R11-REV-2).
        for (refusal in listOf(Attempt.Kept(422, 2001), Attempt.Kept(200, 2001), Attempt.Kept(200, 2011), Attempt.Kept(400, 2011))) {
            toldOnce(DeletedEvent().sync(refusal).sync(refusal).sync(refusal).deletedElsewhere().sync(Attempt.Taken))
        }
        // Turned away once, or never sent.
        for (attempt in listOf(Attempt.Kept(429, 2028), Attempt.Kept(401, null), Attempt.Kept(422, 9001), Attempt.NoConnection)) {
            toldOnce(DeletedEvent().sync(attempt).deletedElsewhere().sync(Attempt.Taken))
        }
        // Sent without an answer first, though it never got there: a refusal says so, and so does a listing with the event.
        val lost = Attempt.Lost(arrives = false)
        toldOnce(DeletedEvent().sync(lost).sync(Attempt.Kept(422, 2001), listed = false).deletedElsewhere().sync(Attempt.Taken))
        toldOnce(DeletedEvent().sync(lost).sync(Attempt.Kept(429, 2028), listed = true).deletedElsewhere().sync(Attempt.Taken))
        toldOnce(DeletedEvent().sync(Attempt.ServerError(taken = false)).sync(Attempt.NoConnection, listed = true).deletedElsewhere().sync(Attempt.Taken))
    }

    @Test
    fun `an answer that did not look at the event leaves an earlier deletion's note alone`() {
        // Taken with the answer lost; the next sync is turned away before the one that finds the event gone. The note dropped
        // for every answer below 500, nobody would have told the guest.
        val taken = Attempt.Lost(arrives = true)
        for (attempt in listOf(Attempt.Kept(429, 2028), Attempt.Kept(401, null), Attempt.Kept(408, null), Attempt.Kept(422, 9001), Attempt.NoConnection)) {
            toldOnce(DeletedEvent().sync(taken).sync(attempt).sync(Attempt.Taken))
        }
        // The same within one call: broken off once Proton had it, and the repeat turned away.
        toldOnce(DeletedEvent().sync(Attempt.Kept(429, 2028, first = taken)).sync(Attempt.Taken))
        // Told already, by a run the app's end broke off: the deletions after it only finish it, whatever their answers (2.2.11).
        val told = SentUpdate.TOLD
        assertFalse(SentUpdate.isDeletion(told))
        for (repeated in listOf(true, false)) assertFalse(SentUpdate.deletedHere(DeleteOpVerdict.ALREADY_GONE, told, repeated))
        assertEquals(told, SentUpdate.afterKept(told, 502, null, repeated = false))
        assertEquals(told, SentUpdate.afterKept(told, 429, 2028, repeated = true))
        assertTrue(body("private fun noteDeletionSent(").contains("if (kept == SentUpdate.DELETION && mapping.updateSent == SentUpdate.TOLD) return"))
        // What an update without an answer left there is no deletion, and stays too.
        val digest = SentUpdate.adding(null, SentUpdate.digestOf(parts())!!)
        assertEquals(digest, SentUpdate.afterKept(digest, 429, 2028, repeated = false))
        // "Not found" over HTTP is no word that Proton has the event.
        for ((http, code) in listOf(404 to null, 422 to 2501)) {
            assertEquals(SentUpdate.DELETION, SentUpdate.afterKept(SentUpdate.DELETION, http, code, repeated = false))
            assertEquals(SentUpdate.DELETION, SentUpdate.afterKept(null, http, code, repeated = true))
            assertNull(SentUpdate.afterKept(null, http, code, repeated = false))
        }
        assertNull(SentUpdate.afterKept(digest, 422, 2001, repeated = false))
        assertFalse(SentUpdate.deletedHere(DeleteOpVerdict.ALREADY_GONE, digest, repeated = false))
    }

    /** The ways Proton may say over HTTP that it does not have the event (EventDownloadFailures.isGone). */
    private val notFound = listOf(404 to null, 422 to 2501)

    @Test
    fun `an answer over HTTP says that the event is gone only where this sync's list of the calendar lacks it too`() {
        val taken = mapOf("Responses" to listOf(mapOf("Index" to 0.0, "Response" to mapOf("Code" to 1000.0))))
        for (listed in listOf(true, false, null)) {
            // Inside a 200 the operation's own result, whatever the list says.
            assertEquals(SyncOpResult(1000, null), deletionResult(200, taken, null, listed))
            assertEquals(SyncOpResult(null, null), deletionResult(200, null, null, listed))
            for ((http, code) in notFound) {
                val op = deletionResult(http, null, code, listed)
                if (listed == false) assertEquals(DeleteOpVerdict.ALREADY_GONE, deleteOpVerdict(op!!.code, op.error)) else assertNull("$http $listed", op)
            }
            // Any other failure is about the request, or a refusal of the deletion.
            for ((http, code) in listOf(422 to 2001, 422 to 9001, 422 to null, 400 to 2011, 401 to null, 429 to 2028, 500 to null, 502 to 2501)) {
                assertNull("$http $code $listed", deletionResult(http, null, code, listed))
            }
        }
        // Without a list the next sync makes one, while an earlier deletion of this phone's may be why Proton does not find it.
        for ((http, code) in notFound) {
            assertTrue(SentUpdate.needsList(SentUpdate.DELETION, http, code, listed = null))
            assertFalse("listed: told already", SentUpdate.needsList(SentUpdate.DELETION, http, code, listed = true))
            assertFalse("no deletion of this phone's went before", SentUpdate.needsList(null, http, code, listed = null))
        }
        assertFalse(SentUpdate.needsList(SentUpdate.DELETION, 429, 2028, listed = null))
    }

    @Test
    fun `a deletion Proton answers with not found over HTTP ends like the operation's own already gone`() {
        for (answer in notFound) {
            // Its answer lost at the first sync, and that answer from then on (review finding R11FIX-REV-2): one request at every
            // sync, the deleted row and its mapping still there after eight, the notice naming the event for good, no mail.
            val lost = DeletedEvent(answer).sync(Attempt.Lost(arrives = true)).syncs(7, Attempt.Taken)
            toldOnce(lost)
            assertEquals("$answer", 2, lost.requests)
            // Lost and repeated within one call: the list of that sync, made before, still has the event; the next one tells.
            val repeated = DeletedEvent(answer).sync(Attempt.Repeated(Attempt.Lost(arrives = true))).syncs(7, Attempt.Taken)
            toldOnce(repeated)
            assertEquals("$answer", 2, repeated.requests)
            // The sync that listed the calendar was turned away, and nothing has changed there since: the next answer has no
            // list to go by, and the sync after it makes one.
            val quiet = DeletedEvent(answer).sync(Attempt.Lost(arrives = true)).sync(Attempt.Kept(429, 2028)).syncs(6, Attempt.Taken)
            toldOnce(quiet)
            assertEquals("$answer", 4, quiet.requests)
            // Deleted on another device, whose client told the guest: nobody here does.
            toldOnce(DeletedEvent(answer).sync(Attempt.NoConnection).deletedElsewhere().syncs(3, Attempt.Taken))
            toldOnce(DeletedEvent(answer).sync(Attempt.Kept(422, 2001)).deletedElsewhere().syncs(3, Attempt.Taken))
        }
    }

    @Test
    fun `not found for an event its calendar's list still has leaves it as it was, and lists the calendar once more at most`() {
        // The calendar or the member may be what Proton does not find. Nothing is taken for deleted, nobody is mailed.
        for ((http, code) in notFound) {
            val answer = Attempt.Kept(http, code)
            val never = DeletedEvent().syncs(8, answer)
            assertTrue(never.waiting)
            assertEquals(0, never.mails)
            assertEquals("$http", 1, never.lists)
            // After a request that got no answer and never arrived: the next list says so, once.
            val lost = DeletedEvent().sync(Attempt.Lost(arrives = false)).syncs(7, answer)
            assertTrue(lost.waiting)
            assertEquals(0, lost.mails)
            assertEquals("$http", 2, lost.lists)
            // Deleted in Proton web in the end, whose client told the guest.
            toldOnce(lost.deletedElsewhere().sync(answer))
        }
    }

    @Test
    fun `a deletion without an answer is no update, and no copy of Proton's is it`() {
        assertTrue(SentUpdate.isDeletion(SentUpdate.DELETION))
        assertFalse(SentUpdate.isDeletion(null))
        assertFalse(SentUpdate.isDeletion(SentUpdate.adding(null, SentUpdate.digestOf(parts())!!)))
        assertFalse(SentUpdate.isCopyOf(SentUpdate.DELETION, protonCopy(parts())))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `an event this phone deleted, the answer lost, is left to the upload, which tells its guests once`() {
        val sent = body("private suspend fun uploadDeletedRow(")
        val noted = sent.indexOf("noteDeletionSent(account, mapping, quiet)")
        assertTrue(sent, noted >= 0 && sent.indexOf("apiClient.syncCalendarEvents(") > noted)
        // An edited occurrence cancelled on this phone the same: its series' update told its guests nothing (R11-REV-4).
        val edit = body("private suspend fun deleteCancelledSingleEdit(")
        val editNoted = edit.indexOf("noteDeletionSent(account, mapping, quiet)")
        assertTrue(edit, editNoted >= 0 && edit.indexOf("apiClient.syncCalendarEvents(") > editNoted)
        val note = body("private fun noteDeletionSent(")
        assertTrue(note, note.startsWith("account: Account, mapping: CalendarEventSyncEntity, quiet: Boolean, kept: String? = SentUpdate.DELETION) {"))
        assertTrue(note, note.contains("if (quiet || mapping.cachedIsOrganizer != 1) return"))
        assertTrue(note, note.contains("calendarEventSyncDao.setUpdateSent(account.name, mapping.protonEventId, kept)"))
        // Gone from Proton's list, it was taken for deleted elsewhere: the deleted row and its mapping went, nobody was told.
        assertTrue(body("private suspend fun applyServerDeletions(").contains(
            "val evToDelete = vanishedEvents(account, provider, serverEventIds, existingEventMappings, " +
                "RemoteDeletionGuard.keptIds(context, gType, account.name))"
        ))
        val vanished = body("private fun vanishedEvents(")
        assertTrue(vanished, vanished.contains(
            "protonId !in serverEventIds && m.androidEventId != null && protonId !in kept && " +
                "!(SentUpdate.isDeletion(m.updateSent) && deletionWaits(provider, m.androidEventId))"
        ))
        // Still listed, it was not deleted: a later deletion elsewhere is not this phone's.
        assertTrue(vanished, vanished.contains(
            "if (protonId in serverEventIds && SentUpdate.isDeletion(m.updateSent)) noteDeletionSent(account, m, quiet = false, kept = null)"
        ))
        // Only while the row asks for it: deleted, or cancelled and not settled; one a calendar app gave back goes with its event.
        assertTrue(body("private fun deletionWaits(").contains(
            "c.moveToFirst() && (c.getInt(0) != 0 || " +
                "(!c.isNull(1) && c.getInt(1) == CalendarContract.Events.STATUS_CANCELED && c.getInt(2) != 0))"
        ))
        val settle = body("private suspend fun settleDeleteResponse(")
        assertTrue(settle, settle.contains("val repeated = UnansweredAttempt.before(response.raw())"))
        assertTrue(settle, settle.contains("if (SentUpdate.deletedHere(verdict, mapping.updateSent, repeated)) {"))
        assertTrue("the record goes before the mail", settle.contains(
            "if (!suppressAttendeeEmails) { calendarEventSyncDao.setUpdateSent(account.name, mapping.protonEventId, SentUpdate.TOLD) " +
                "sendDeletionCancellations(account, provider, androidEventId, mapping, calInfo, keepRow) }"
        ))
    }

    @Test
    fun `what is kept of a deletion follows Proton's answer, and a request that never went leaves it as it was`() {
        val settle = body("private suspend fun settleDeleteResponse(")
        // An operation's verdict, before the refused event is put back with its mapping, and an answer over HTTP.
        val judged = settle.indexOf(
            "if (verdict == DeleteOpVerdict.REFUSED || verdict == DeleteOpVerdict.REJECTED) { " +
                "noteDeletionSent(account, mapping, suppressAttendeeEmails, SentUpdate.afterKept(mapping.updateSent, response.code(), op.code, repeated)) }"
        )
        val turnedAway = settle.indexOf(
            "noteDeletionNotTaken(account, mapping, suppressAttendeeEmails, response.code(), protonCode, repeated, listed)"
        )
        assertTrue(settle, judged >= 0 && settle.indexOf("restoreRefused(") > judged && turnedAway > judged)
        assertTrue(settle, turnedAway < settle.indexOf("if (isReadOnlyCalendar) {"))
        assertTrue(body("private fun noteDeletionNotTaken(").contains(
            "val kept = SentUpdate.afterKept(mapping.updateSent, httpCode, protonCode, repeated) noteDeletionSent(account, mapping, quiet, kept) " +
                "if (SentUpdate.needsList(kept, httpCode, protonCode, listed)) runBlocking { resetCalendarCursor(account, mapping.protonCalendarId) }"
        ))
        // Not found over HTTP goes the way of the operation's own verdict where the list of this run says the same (R11FIX-REV-2).
        val read = settle.indexOf(
            "val listed = runNotes?.onProton(mapping.protonCalendarId, mapping.protonEventId) " +
                "val op = deletionResult(response.code(), response.body(), protonCode, listed) if (op != null) {"
        )
        assertTrue(settle, read >= 0 && settle.indexOf("val verdict = deleteOpVerdict(op.code, op.error)") > read && judged > read)
        val threw = body("private fun deletionThrew(")
        assertTrue(threw, threw.contains("if (DefaultCalendarChoices.nothingSent(e)) noteDeletionSent(account, mapping, quiet, kept = mapping.updateSent)"))
        for (sender in listOf("private suspend fun uploadDeletedRow(", "private suspend fun deleteCancelledSingleEdit(")) {
            assertTrue(body(sender), body(sender).contains("deletionThrew(account, mapping, quiet, e, syncResult)"))
        }
        // The client that counts the attempts is the one the app sends with, and every call carries the mark.
        val network = File("src/main/java/me/proton/sync/di/NetworkModule.kt").readText()
        assertTrue(network.contains("): OkHttpClient = clientOf(authInterceptor, tokenRefreshAuthenticator)"))
        assertTrue(File("src/main/java/me/proton/sync/api/AuthInterceptor.kt").readText().contains("UnansweredAttempt.watch(requestBuilder, originalRequest)"))
    }

    @Test
    fun `an update is recorded before its request, and its answer or a download write takes the record off`() {
        val op = body("private fun buildUpdateSyncOp(")
        val noted = op.indexOf("noteUpdateSent(account, protonEventId, sharedParts)")
        assertTrue(op, noted >= 0 && op.indexOf("sharedEventContent = sharedParts,") > noted)
        val upload = body("private suspend fun uploadUpdateEvent(")
        assertTrue(upload, upload.indexOf("val updateSyncOp = buildUpdateSyncOp(") in 0 until upload.indexOf("apiClient.syncCalendarEvents("))
        val note = adapter.substringAfter("private fun noteUpdateSent(").substringBefore("\n    /**").let { squash(code(it)) }
        assertTrue(note, note.contains("calendarEventSyncDao.setUpdateSent(account.name, protonEventId, SentUpdate.adding(before, digest))"))
        assertTrue(note, note.contains("val before = calendarEventSyncDao.getByProtonId(account.name, protonEventId)?.updateSent"))
        assertTrue(body("private fun buildUpdatedMapping(").contains("updateSent = null"))
        // A downloaded event's mapping is made anew, without it.
        assertFalse(body("private fun buildFetchedMapping(").contains("updateSent"))
    }

    @Test
    fun `the download leaves the phone's own update to the upload before any question`() {
        val check = body("private fun classifyLocalCollision(")
        val held = check.indexOf("if (EventConflictGuard.isHeld(context, account.name, event.id)) {")
        val mine = check.indexOf("if (EventConflictGuard.isLocalWins(context, account.name, event.id)) {")
        val own = check.indexOf(
            "if (existing != null && localRowId != null && isOwnLostUpdate(provider, event, existing, localRowId, locallyDirtyIds)) { " +
                "return LocalCollision.SKIP_EVENT }"
        )
        val asks = check.indexOf("val currentFingerprint = EventConflictGuard.fingerprintLocalRow(provider, localRowId)")
        assertTrue(check, held >= 0 && mine > held && own > mine && asks > own)
        val lost = body("private fun isOwnLostUpdate(")
        assertTrue(lost, lost.contains("if (!SentUpdate.isCopyOf(existing.updateSent, event)) return false"))
        // While something of it waits: the row, or a cancelled occurrence, which goes up as the series' update.
        assertTrue(lost, lost.contains("if (rowId !in locallyDirtyIds && rowId !in parentsOfRows(provider, locallyDirtyIds)) return false"))
        // The upload reads Proton's copy for it, and does not wait for a version that is its own.
        assertTrue(body("private suspend fun resolveUpdateBaseline(").contains("existingMapping.updateSent == null &&"))
        assertTrue(body("private fun meetsNewerCopy(").contains("if (SentUpdate.isCopyOf(mapping.updateSent, event)) return false"))
    }

    @Test
    fun `the guests owed an email are kept before the request and dropped as they are told`() {
        val plan = body("private fun planUpdateGuests(")
        assertTrue(plan, plan.contains("val owed = owedEmails(prefs, protonEventId, existingMapping.updateSent, existingEvent)"))
        // Kept in one step with the update's digest, once the update is ready (review finding R11-REV-7): kept by the plan,
        // before it was built, they stood without a digest when that failed, as if Proton had acknowledged the update.
        assertFalse(plan, plan.contains("rememberOwedEmails("))
        val op = body("private fun buildUpdateSyncOp(")
        val together = op.indexOf("if (noteUpdateSent(account, protonEventId, sharedParts)) { rememberOwedEmails(protonEventId, guestPlan.recipients)")
        assertTrue(op, together > op.lastIndexOf("return null"))
        assertEquals(1, Regex("rememberOwedEmails\\(protonEventId, ").findAll(squash(code(adapter))).count())
        // Only what Proton has: an update that never got there and was undone since is nothing to tell.
        assertTrue(body("private fun owedEmails(").contains(
            "if (updateSent != null && (copy == null || !SentUpdate.isCopyOf(updateSent, copy))) return InviteRecipients.NONE"
        ))
        assertTrue(plan, plan.contains("owedUpdates = owed.updatees, owedCancellations = owed.removed"))
        val kept = body("private fun rememberOwedEmails(")
        assertTrue(kept, kept.contains("if (recipients.updatees.isEmpty() && recipients.removed.isEmpty()) return forgetOwedEmails(protonEventId)"))
        val done = body("private fun finishUpdateSuccess(")
        val dropped = done.indexOf("forgetOwedEmails(protonEventId)")
        // Each as its email is noted, the rest after the last one: the app may end while one is made (2.2.11, reviews of B-126).
        assertTrue(done, done.indexOf("sendUpdateInviteEmails(") in 0 until dropped)
        assertTrue(File("src/main/java/me/proton/sync/calendar/CalendarInviteSender.kt").readText().contains("UnsureEmailStore.owedNoLonger(prefs, note)"))
        // And the dates of occurrences deleted on the phone are told once, though they get into the row after the emails.
        assertTrue(done, done.indexOf("putStringSet(\"invite_exdates_told_\$protonEventId\", parts.newExdates.toSet().ifEmpty { null }).commit()") in 0 until done.indexOf("sendUpdateInviteEmails("))
        val back = body("private suspend fun uploadCancelledOccurrenceParent(")
        assertTrue("last, once the row and its record have them", back.indexOf("remove(\"invite_exdates_told_\$it\").commit()") > back.indexOf("sharedFingerprint = sent.fingerprint"))
        // Another version that came down since took their place, and an event that is gone takes them along.
        assertTrue(body("private fun forgetOwedOfOtherVersion(").contains(
            "if (SentUpdate.endsOwed(mapped = existing != null, existing?.updateSent, event)) forgetOwedEmails(event.id)"
        ))
        assertTrue(body("private fun writeFetchedEventRows(").contains("forgetOwedOfOtherVersion(event, existing)"))
        assertTrue(body("private fun forgetInviteRecords(").contains(
            ".remove(\"invite_owed_\$protonEventId\") .remove(\"invite_removed_\$protonEventId\")"
        ))
        // A change Proton refused for good is nothing to tell anybody, unless an earlier one may be there.
        assertTrue(body("private fun settleUpdateOpResponse(").contains(
            "if (gaveUp && existingMapping.updateSent == null) forgetOwedEmails(protonEventId)"
        ))
    }
}
