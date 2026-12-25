package me.proton.sync.calendar

import com.google.gson.Gson
import me.proton.sync.api.models.CalendarEventDetail
import me.proton.sync.api.models.EventPart
import me.proton.sync.db.entities.CalendarEventSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A new event whose create Proton took and whose answer was lost is there once, on Proton and on the phone, and its guests are
 * invited once (SentCreate, 2.2.10, round 12). Through round 11 the next sync sent it as new again, under another UID, and
 * Proton's first one came down beside it. Made-up values only.
 */
class SentCreateTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val CALENDAR = "made-up-calendar"
        const val UID = "event-uid@proton.me"
        const val ACCOUNT = "Work"
        const val ME = "me@example.com"
        const val ANNA = "anna@example.org"
        const val BEN = "ben@example.org"
        const val OCCURRENCE = "RECURRENCE-ID;TZID=Europe/Berlin:20270104T100000"
        val OWN = setOf(ME)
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

    private fun inOrder(text: String, vararg steps: String) {
        var from = 0
        for (step in steps) {
            val at = text.indexOf(step, from)
            assertTrue("\"$step\" missing after position $from in:\n$text", at >= 0)
            from = at + step.length
        }
    }

    private fun record(
        uid: String = UID, occurrence: String = "", digests: String = "0a0a", invited: Set<String> = setOf(ANNA, BEN), asksAgain: Boolean = false
    ) = SentCreate.Record(CALENDAR, uid, occurrence, digests, "shared-print", "guest-print", setOf(ANNA, BEN, ME), invited, asksAgain)

    // ---- What is kept with the row -------------------------------------------------------------------------------------------

    @Test
    fun `the record survives in the row, and says nothing where it is printed`() {
        val kept = record(occurrence = OCCURRENCE, digests = "0a0a,0b0b", asksAgain = true)
        val read = SentCreate.parse(kept.text())!!
        assertEquals(CALENDAR, read.calendarId)
        assertEquals(UID, read.uid)
        assertEquals(OCCURRENCE, read.recurrenceId)
        assertEquals("0a0a,0b0b", read.digests)
        assertEquals("shared-print", read.fingerprint)
        assertEquals("guest-print", read.guestFingerprint)
        assertEquals(setOf(ANNA, BEN, ME), read.guests)
        assertEquals(setOf(ANNA, BEN), read.invited)
        assertTrue(read.asksAgain)
        assertFalse(kept.toString(), kept.toString().contains("example"))
        // An event with no guests, and texts that are none of the app's.
        val alone = SentCreate.parse(SentCreate.Record(CALENDAR, UID, "", "0a0a", "shared-print", null, setOf(ME), emptySet(), false).text())!!
        assertNull(alone.guestFingerprint)
        assertEquals("", alone.recurrenceId)
        assertEquals(emptySet<String>(), alone.invited)
        assertFalse(alone.asksAgain)
        for (text in listOf(null, "", " ", "anything", "{}", "[]", "{\"uid\":\"x\"}")) assertNull(text, SentCreate.parse(text))
    }

    @Test
    fun `it goes with an answer that says Proton did not take the create, and stays after a server error`() {
        for (answered in listOf(200, 400, 401, 403, 404, 408, 409, 422, 429)) assertFalse("$answered", SentCreate.keptAfter(answered))
        for (failed in listOf(500, 502, 503, 504)) assertTrue("$failed", SentCreate.keptAfter(failed))
    }

    // ---- The event it made ---------------------------------------------------------------------------------------------------

    private fun parts(text: String) = listOf(
        EventPart(type = 2, data = "BEGIN:VEVENT\r\nUID:$UID\r\nEND:VEVENT", signature = "sig", memberId = null, author = null),
        EventPart(type = 3, data = text, signature = "sig", memberId = null, author = null)
    )

    private fun event(id: String, text: String, uid: String = UID, organizer: Int = 1): CalendarEventDetail = Gson().fromJson(
        Gson().toJson(
            mapOf(
                "ID" to id, "UID" to uid, "IsOrganizer" to organizer, "LastEditTime" to 1_766_300_500,
                "SharedEvents" to parts(text).map { mapOf("Type" to it.type, "Data" to it.data, "Signature" to it.signature) }
            )
        ),
        CalendarEventDetail::class.java
    )

    private fun digest(text: String): String = SentUpdate.digestOf(parts(text))!!

    @Test
    fun `an event is the one of a create by its UID, and an occurrence by its own date too`() {
        assertTrue(SentCreate.isOf(record(), UID, null))
        assertTrue(SentCreate.isOf(record(), UID, ""))
        assertFalse("another event", SentCreate.isOf(record(), "other-uid@proton.me", null))
        assertFalse("an edited occurrence of it", SentCreate.isOf(record(), UID, OCCURRENCE))
        val one = record(occurrence = OCCURRENCE)
        assertTrue(SentCreate.isOf(one, UID, OCCURRENCE))
        assertTrue("written in another zone", SentCreate.isOf(one, UID, "RECURRENCE-ID:20270104T090000Z"))
        assertFalse("the series", SentCreate.isOf(one, UID, null))
        assertFalse("another occurrence", SentCreate.isOf(one, UID, "RECURRENCE-ID;TZID=Europe/Berlin:20270111T100000"))
    }

    @Test
    fun `the create's own copy comes first, then one changed since, never one another row has or somebody else's meeting`() {
        val own = event("own", "sent")
        val changed = event("changed", "changed in Proton web")
        val kept = record(digests = digest("sent"))
        fun find(events: List<CalendarEventDetail>, taken: Set<String> = emptySet()) = SentCreate.find(kept, events, { null }) { it.id in taken }
        assertSame(own, find(listOf(changed, own)))
        assertSame(changed, find(listOf(changed)))
        assertNull(find(emptyList()))
        // The row a calendar app split the series from has the same UID.
        assertNull(find(listOf(changed), taken = setOf("changed")))
        assertSame(own, find(listOf(changed, own), taken = setOf("changed")))
        assertNull("another UID", find(listOf(event("other", "sent", uid = "other-uid@proton.me"))))
        // An invitation to the meeting the user had imported as a file.
        assertNull(find(listOf(event("invitation", "from the organiser", organizer = 0))))
        // The series and its edited occurrences all have that UID.
        val lines = mapOf("series" to null, "one" to OCCURRENCE)
        val both = listOf(event("series", "series"), event("one", "one"))
        assertEquals("series", SentCreate.find(kept, both, { lines[it.id] }) { false }?.id)
        assertEquals("one", SentCreate.find(record(occurrence = OCCURRENCE), both, { lines[it.id] }) { false }?.id)
    }

    @Test
    fun `of two rows with one UID each gets the event its own create made, never the other one's`() {
        val first = record(digests = digest("first"))
        val second = record(digests = digest("second"))
        fun find(kept: SentCreate.Record, other: SentCreate.Record, vararg events: CalendarEventDetail) =
            SentCreate.find(kept, events.toList(), { null }, listOf(other)) { false }
        // Neither answer came, and only the second create got there: the first row is asked for first (R12-REV-2).
        val arrived = event("made by the second", "second")
        assertNull(find(first, second, arrived))
        assertSame(arrived, find(second, first, arrived))
        // One that neither of them made as it is there now may be either's.
        val changed = event("changed", "changed in Proton web")
        assertSame(changed, find(first, second, arrived, changed))
    }

    @Test
    fun `the link says what was sent, so Proton's copy is known for this phone's and read before the update`() {
        val copy = event("proton-event", "sent")
        val link = SentCreate.mappingOf(ACCOUNT, 7, record(occurrence = OCCURRENCE, digests = digest("sent")), copy)
        assertEquals(listOf(ACCOUNT, CALENDAR, "proton-event"), listOf(link.accountName, link.protonCalendarId, link.protonEventId))
        assertEquals(7L, link.androidEventId)
        assertEquals(UID, link.cachedUid)
        assertEquals(OCCURRENCE, link.cachedRecurrenceId)
        assertEquals("shared-print", link.sharedFingerprint)
        assertEquals("guest-print", link.guestFingerprint)
        assertEquals(1, link.cachedIsOrganizer)
        // The download: nothing to ask, the upload deals with it. And not for an event of the one-time repair.
        assertTrue(SentUpdate.isCopyOf(link.updateSent, copy))
        assertFalse(SentUpdate.isDeletion(link.updateSent))
        assertTrue(UpdateCache.newerOnProton(copy.changeTime, link.lastModified))
        assertFalse(RepairHold.waitsForDownload(link.lastModified, keepMine = false, answerOnly = false))
        // The upload: an update of the event as Proton has it.
        assertNull(link.cachedSharedKeyPacket)
        assertNull(SentCreate.mappingOf(ACCOUNT, 7, record(), copy).cachedRecurrenceId)
    }

    @Test
    fun `an event that is not as it was sent is linked without a version both sides had`() {
        val other = event("other", "changed in Proton web")
        val link = SentCreate.mappingOf(ACCOUNT, 7, record(digests = digest("sent")), other)
        assertEquals("other", link.protonEventId)
        assertEquals(7L, link.androidEventId)
        // Recorded, what the phone sent would pass for it, and Proton's version be written over a row not touched since (R12-REV-2).
        assertNull(link.sharedFingerprint)
        assertNull(link.guestFingerprint)
        assertEquals(EventConflictGuard.Resolution.CONFLICT, EventConflictGuard.classify(link.sharedFingerprint, "shared-print"))
        assertFalse(SentUpdate.isCopyOf(link.updateSent, other))
        assertTrue(UpdateCache.newerOnProton(other.changeTime, link.lastModified))
    }

    // ---- The invitations ----------------------------------------------------------------------------------------------------

    @Test
    fun `what is kept of the invitations is a create's whose every email failed`() {
        val new = SentCreate.invitations(record())
        assertEquals(setOf(ANNA, BEN, ME), new.list)
        assertEquals(setOf(ANNA, BEN), new.failed)
        assertEquals("nobody has it yet", emptySet<String>(), new.sent)
        assertEquals(emptySet<String>(), new.again)
        // The guests of a series have it already: they are told of the changed occurrence, and asked again where it moved.
        val one = SentCreate.invitations(record(occurrence = OCCURRENCE))
        assertEquals(setOf(ANNA, BEN), one.sent)
        assertEquals(setOf(ANNA, BEN), one.failed)
        assertEquals(emptySet<String>(), one.again)
        assertEquals(setOf(ANNA, BEN), SentCreate.invitations(record(occurrence = OCCURRENCE, asksAgain = true)).again)
        // Invitations off, or a full re-sync's row: the guest list alone.
        val quiet = SentCreate.invitations(record(invited = emptySet()))
        assertEquals(setOf(ANNA, BEN, ME), quiet.list)
        assertTrue(quiet.failed.isEmpty() && quiet.sent.isEmpty() && quiet.again.isEmpty())
    }

    // ---- A phone, Proton and the syncs between them, as the adapter puts the rules together ----------------------------------

    /** What becomes of a request. */
    private enum class Net { ANSWERED, ANSWER_LOST, NEVER_ARRIVED, NO_CONNECTION }

    /**
     * One event made on the phone, with guests, and one calendar of Proton's. [occurrence]: it is a changed occurrence of a
     * series its guests have. [sync] looks for a create without an answer, downloads, and uploads, with the real rules.
     */
    private inner class World(var guests: Set<String> = setOf(ANNA, BEN), val occurrence: String = "", val invites: Boolean = true) {
        val proton = ArrayList<CalendarEventDetail>()
        private val listed = HashMap<String, Set<String>>()
        private var made = 0
        var title = "Made-up title"
        var dirty = true
        var uid: String? = null
        var kept: String? = null
        var mapping: CalendarEventSyncEntity? = null
        val prefs = HashMap<String, Set<String>>()

        /** Every email, in order: what and to whom. */
        val mails = ArrayList<String>()
        /** Events of Proton's that came down beside the phone's own. */
        val twins = HashSet<String>()
        var questions = 0
        var updates = 0

        private fun fingerprint() = EventConflictGuard.fingerprintOf(listOf(title))
        private fun content() = "$title|${made++}"

        fun sync(create: Net = Net.ANSWERED, lookup: Net = Net.ANSWERED, diesBeforeMails: Boolean = false) {
            val notes = CalendarRunNotes()
            link(notes, lookup)
            for (event in proton) download(notes, event)
            // A question holds both versions until it is answered.
            if (!dirty || questions > 0) return
            if (mapping != null) return update()
            if (!notes.awaitsCreate(1)) create(create, diesBeforeMails)
        }

        private fun link(notes: CalendarRunNotes, lookup: Net) {
            val record = SentCreate.parse(kept) ?: return
            if (mapping == null) {
                if (lookup != Net.ANSWERED) return notes.awaitCreate(1, record)
                val event = SentCreate.find(record, proton.filter { it.uid == record.uid }, { occurrence }) { it.id in twins }
                    ?: return run { if (!dirty) kept = null }
                if (SentUpdate.isCopyOf(record.digests, event)) remember(record)
                mapping = SentCreate.mappingOf(ACCOUNT, 1, record, event)
            }
            kept = null
        }

        private fun remember(record: SentCreate.Record) = SentCreate.invitations(record).let {
            prefs["list"] = it.list
            if (it.failed.isNotEmpty()) prefs += mapOf("sent" to it.sent, "failed" to it.failed, "again" to it.again)
        }

        private fun download(notes: CalendarRunNotes, event: CalendarEventDetail) {
            val known = mapping?.takeIf { it.protonEventId == event.id }
            when {
                known == null -> if (event.id !in twins && !notes.mayBeAwaited(CALENDAR, event.uid) { occurrence }) twins += event.id
                !UpdateCache.newerOnProton(event.changeTime, known.lastModified) || SentUpdate.isCopyOf(known.updateSent, event) -> Unit
                dirty && EventConflictGuard.classify(known.sharedFingerprint, fingerprint()) == EventConflictGuard.Resolution.CONFLICT -> questions++
                else -> {
                    title = event.sharedEvents.last().data.substringBefore('|')
                    // As recordGuestBaseline: Proton's list, for an event this app never mailed about.
                    if ("sent" !in prefs) prefs["list"] = listed.getValue(event.id)
                    mapping = known.copy(lastModified = event.changeTime, sharedFingerprint = fingerprint(), updateSent = null)
                }
            }
        }

        private fun create(net: Net, diesBeforeMails: Boolean) {
            val id = uid ?: "random-${made++}@proton.me"
            val text = content()
            val before = SentCreate.parse(kept)?.digests
            val record = SentCreate.Record(
                CALENDAR, id, occurrence, SentUpdate.adding(before, digest(text)), fingerprint(), null, guests + ME,
                invited = if (invites) guests else emptySet(), asksAgain = occurrence.isNotEmpty()
            )
            uid = id
            kept = record.text()
            if (net == Net.NO_CONNECTION && SentUpdate.countOf(record.digests) == 1) kept = null
            if (net == Net.NO_CONNECTION || net == Net.NEVER_ARRIVED) return
            // Proton takes a UID once in a calendar.
            assertTrue("created twice", proton.none { it.uid == id })
            val event = event("proton-${made++}", text, uid = id)
            proton += event
            listed[event.id] = guests
            if (net == Net.ANSWER_LOST) return
            remember(record)
            mapping = SentCreate.mappingOf(ACCOUNT, 1, record, event).copy(lastModified = event.changeTime, updateSent = null)
            kept = null
            if (diesBeforeMails) return
            // As sendCreateInvites: whoever was not sent it yet, or whose email failed.
            val needs = if (invites) guests - prefs["sent"].orEmpty() + prefs["failed"].orEmpty() else emptySet()
            settleMails(invitees = if (occurrence.isEmpty()) needs else emptySet(), updatees = if (occurrence.isEmpty()) emptySet() else needs)
            dirty = false
        }

        private fun update() {
            val event = proton.single { it.id == mapping!!.protonEventId }
            val server = listed.getValue(event.id)
            val previous = prefs["list"]
            val plan = planInviteRecipients(
                previous = previous, current = guests, own = OWN, prevSent = prefs["sent"].orEmpty(), prevFailed = prefs["failed"].orEmpty(),
                sendInvites = invites, sendUpdates = true, sendCancellations = true, sharedChanged = mapping!!.sharedFingerprint != fingerprint(),
                onServer = server intersect guests, recordedOnServer = (previous.orEmpty() - guests) intersect server,
                previousFromProton = previous != null && "sent" !in prefs
            )
            updates++
            val now = event(event.id, content(), uid = event.uid)
            proton[proton.indexOf(event)] = now
            listed[event.id] = guests
            mapping = mapping!!.copy(lastModified = now.changeTime, sharedFingerprint = fingerprint(), updateSent = null)
            settleMails(plan.invitees, plan.updatees, plan.removed)
            dirty = false
        }

        private fun settleMails(invitees: Set<String>, updatees: Set<String>, removed: Set<String> = emptySet()) {
            for (guest in removed.sorted()) mails += "cancellation to $guest"
            for (guest in invitees.sorted()) mails += "invitation to $guest"
            for (guest in updatees.sorted()) mails += "update to $guest"
            if (invites) prefs += mapOf("sent" to prefs["sent"].orEmpty() + invitees + updatees, "failed" to emptySet(), "list" to guests + ME)
        }

        fun edit(newTitle: String = title, newGuests: Set<String> = guests) = also {
            title = newTitle
            guests = newGuests
            dirty = true
        }

        /** The event gets the title [newTitle] in Proton web. */
        fun changedInWeb(newTitle: String) {
            proton[0] = event(proton[0].id, "$newTitle|web", uid = proton[0].uid)
        }

        /** The answer "Keep Proton's": the phone's edit is dropped, and the next sync brings Proton's version. */
        fun keepProtons() {
            questions = 0
            dirty = false
        }

        /** The user was asked once, and until the answer the phone keeps [onPhone] and Proton [onProton], with nobody mailed. */
        fun askedAbout(onPhone: String, onProton: String) {
            assertEquals("questions", 1, questions)
            assertEquals(onPhone, title)
            assertTrue("the phone's version waits for the answer", dirty)
            assertEquals("$onProton|web", proton.single().sharedEvents.last().data)
            assertEquals("events beside the phone's own", emptySet<String>(), twins)
            assertEquals(emptyList<String>(), mails)
        }

        /** Proton has the event once, the phone has it once, both the same, and the row waits for nothing. */
        fun settledOnce(vararg expectedMails: String) {
            assertEquals("events on Proton", 1, proton.size)
            assertEquals("events beside the phone's own", emptySet<String>(), twins)
            assertEquals(proton.single().id, mapping?.protonEventId)
            assertEquals(title, proton.single().sharedEvents.last().data.substringBefore('|'))
            assertFalse("still waiting", dirty)
            assertNull(kept)
            assertEquals(expectedMails.toList(), mails)
        }
    }

    private val invited = arrayOf("invitation to $ANNA", "invitation to $BEN")

    @Test
    fun `an event whose answer was lost is there once, and its guests are invited once`() {
        World().apply { sync(); settledOnce(*invited) }
        World().apply {
            sync(create = Net.ANSWER_LOST)
            assertEquals("nobody is told before Proton said it has the event", emptyList<String>(), mails)
            sync()
            assertEquals(1, updates)
            settledOnce(*invited)
            // And nothing more of it.
            sync()
            settledOnce(*invited)
        }
        // Several syncs without an answer.
        World().apply {
            sync(create = Net.NEVER_ARRIVED)
            sync(create = Net.ANSWER_LOST)
            sync(lookup = Net.NO_CONNECTION)
            sync()
            settledOnce(*invited)
        }
    }

    @Test
    fun `one that did not get there goes again, under the same UID`() {
        World().apply {
            sync(create = Net.NEVER_ARRIVED)
            val first = uid
            assertNotNull(kept)
            sync()
            assertEquals(first, uid)
            assertEquals(0, updates)
            settledOnce(*invited)
        }
        // Nothing went out: nothing to look for.
        World().apply {
            sync(create = Net.NO_CONNECTION)
            assertNull(kept)
            sync()
            settledOnce(*invited)
        }
        // After one that may have got there, it is still looked for.
        World().apply {
            sync(create = Net.NEVER_ARRIVED)
            sync(create = Net.NO_CONNECTION)
            assertNotNull(kept)
        }
    }

    @Test
    fun `what is kept of a create goes once Proton does not have the event and nothing of it waits to go up`() {
        World().apply {
            sync(create = Net.NEVER_ARRIVED)
            // Its start moved to 1958 meanwhile, so the upload gave it up (giveUpForItsDate): kept, every sync asked for it (R12-REV-5).
            dirty = false
            sync()
            assertNull(kept)
            assertTrue(proton.isEmpty() && mapping == null)
        }
        // Not before Proton could be asked: it may have the event, which would come down beside the phone's.
        World().apply {
            sync(create = Net.ANSWER_LOST)
            dirty = false
            sync(lookup = Net.NO_CONNECTION)
            assertNotNull(kept)
            sync()
            assertEquals(proton.single().id, mapping?.protonEventId)
            assertEquals(emptySet<String>(), twins)
        }
    }

    @Test
    fun `while Proton cannot be asked the event waits, and Proton's copy does not come down beside it`() {
        World().apply {
            sync(create = Net.ANSWER_LOST)
            repeat(2) {
                sync(lookup = Net.NO_CONNECTION)
                assertEquals(1, proton.size)
                assertEquals(emptySet<String>(), twins)
                assertTrue(dirty)
                assertNotNull(kept)
            }
            sync()
            settledOnce(*invited)
        }
    }

    @Test
    fun `an edit made since goes up too, and its guests are invited to the event as it is`() {
        World().apply {
            sync(create = Net.ANSWER_LOST)
            edit("Edited since")
            sync()
            assertEquals("no question which version to keep", 0, questions)
            settledOnce(*invited)
        }
        // A guest added since is invited with the others, once.
        World(guests = setOf(ANNA)).apply {
            sync(create = Net.ANSWER_LOST)
            edit(newGuests = setOf(ANNA, BEN))
            sync()
            settledOnce(*invited)
        }
    }

    @Test
    fun `a guest taken off before the next sync hears nothing of an event they were never invited to`() {
        World().apply {
            sync(create = Net.ANSWER_LOST)
            edit(newGuests = setOf(ANNA))
            sync()
            settledOnce("invitation to $ANNA")
        }
        // The guests of a series have the occurrence that changed: the one taken off it is told.
        World(occurrence = OCCURRENCE).apply {
            sync(create = Net.ANSWER_LOST)
            edit(newGuests = setOf(ANNA))
            sync()
            settledOnce("cancellation to $BEN", "update to $ANNA")
        }
        // And so is one who has the invitation.
        World().apply {
            sync()
            edit(newGuests = setOf(ANNA))
            sync()
            settledOnce(*invited, "cancellation to $BEN", "update to $ANNA")
        }
        // Proton is told to take the guest off whoever is mailed: from its own list.
        assertTrue(body("private fun planUpdateGuests(").contains("removedFromProton = recordedOnServer.orEmpty() - own,"))
    }

    @Test
    fun `the guests of a series are told of its changed occurrence once`() {
        World(occurrence = OCCURRENCE).apply {
            sync(create = Net.ANSWER_LOST)
            sync()
            assertEquals(setOf(ANNA, BEN), prefs["again"])
            settledOnce("update to $ANNA", "update to $BEN")
        }
    }

    @Test
    fun `with the invitations switched off nobody is mailed`() {
        World(invites = false).apply {
            sync(create = Net.ANSWER_LOST)
            sync()
            settledOnce()
        }
    }

    @Test
    fun `an event that is not on Proton as it was sent is linked, and the user is asked which version to keep`() {
        // Changed in Proton web since, whose client told the guests: nobody is invited again.
        World().apply {
            sync(create = Net.ANSWER_LOST)
            changedInWeb("Changed in Proton web")
            sync()
            askedAbout(onPhone = "Made-up title", onProton = "Changed in Proton web")
            keepProtons()
            sync()
            assertEquals("Changed in Proton web", title)
            settledOnce()
        }
        // Changed on both sides.
        World().apply {
            sync(create = Net.ANSWER_LOST)
            changedInWeb("Changed in Proton web")
            edit("Edited since")
            sync()
            askedAbout(onPhone = "Edited since", onProton = "Changed in Proton web")
        }
        // Another event of that UID, as every occurrence of a series has: the create never got there, and seeing nothing in Proton
        // web the user changed the same occurrence there. It replaced the phone's change without a question (R12-REV-2).
        World(occurrence = OCCURRENCE).apply {
            sync(create = Net.NEVER_ARRIVED)
            proton += event("changed in Proton web", "Another change of it|web", uid = uid!!)
            sync()
            askedAbout(onPhone = "Made-up title", onProton = "Another change of it")
        }
    }

    @Test
    fun `a sync that ends between Proton's answer and its emails leaves them to the next one`() {
        World().apply {
            sync(diesBeforeMails = true)
            assertEquals(emptyList<String>(), mails)
            sync()
            settledOnce(*invited)
        }
    }

    // ---- The run's notes ----------------------------------------------------------------------------------------------------

    @Test
    fun `only an event that may be an awaited one is left on Proton`() {
        val notes = CalendarRunNotes()
        var read = 0
        val line = { read++; null }
        assertFalse(notes.awaitsCreate(7))
        assertFalse(notes.mayBeAwaited(CALENDAR, UID, line))
        notes.awaitCreate(7, record())
        assertTrue(notes.awaitsCreate(7))
        assertFalse(notes.awaitsCreate(8))
        assertFalse(notes.mayBeAwaited(CALENDAR, "other-uid@proton.me", line))
        assertFalse(notes.mayBeAwaited("another-calendar", UID, line))
        assertEquals("its text is read only for one of that UID", 0, read)
        assertTrue(notes.mayBeAwaited(CALENDAR, UID, line))
        assertFalse(notes.mayBeAwaited(CALENDAR, UID) { OCCURRENCE })
    }

    // ---- Where it is wired ----------------------------------------------------------------------------------------------------

    @Test
    fun `Proton is asked before anything comes down or goes up`() {
        inOrder(
            body("private suspend fun performCalendarSync("),
            "applyBulkDeletionRestore(", "val calendars = fetchCalendarList(", "linkSentCreates(account, provider, calendars, syncResult)",
            "prepareCalendarJob(", "syncCalendarEvents(", "reconcileDeletedEvents(account, provider, syncResult)", "uploadDirtyEvents("
        )
        val link = body("private fun linkSentCreates(")
        inOrder(
            link, "SentCreate.unanswered(provider, account, TAG)", "if (rows.isEmpty()) return",
            // A calendar that is gone from Proton, or another one than the row's, is not asked.
            "row.record?.takeIf { it.calendarId in listed && it.calendarId == (calendarOf[row.calendarRow] ?: it.calendarId) }",
            // Linked in a run that ended before the row said so.
            "if (mapping != null) { writeSyncIdBack(provider, account, row.id, mapping.protonEventId) }",
            "else if (record == null) { SentCreate.forget(provider, account, row.id, TAG) }",
            // With Proton out of reach the rest is not asked for one by one.
            "val events = if (answered) eventsOfUid(account, row.id, record, syncResult) else null", "answered = events != null",
            "runNotes?.awaitCreate(row.id, record)",
            "linkCreated(account, provider, row.id, record, events, others = rows.filter { it.id != row.id }.mapNotNull { it.record })",
            // It is not there: the row goes up again, or has nothing left to send, given up for its date since.
            "if (CalendarRunNotes.holdsEdit(provider, row.id) == false) SentCreate.forget(provider, account, row.id, TAG) else SyncLog.i("
        )
        val ask = body("private fun eventsOfUid(")
        assertTrue(ask, ask.contains("apiClient.getCalendarEventsByUid(account.name, record.calendarId, record.uid, page, SentCreate.PAGE_SIZE)"))
        assertTrue(ask, ask.contains("EventListPaging.hasMore(response.body()?.more, SentCreate.PAGE_SIZE, received.size, page++)"))
        inOrder(
            ask, "if (!EventUploadRefusals.isRefusal(response.code(), ProtonApiError.parse(errorBody)?.first)) { answered = false",
            "reportUploadNotTaken(account, syncResult, rowId, response.code(), errorBody, \"save an event to Proton\", null)",
            "if (answered) events else null", "uploadThrew(account, syncResult, rowId, "
        )
        val made = body("private fun linkCreated(")
        inOrder(
            made, "SentCreate.find(record, events, { extractEventCacheFields(it).recurrenceId }, others)", "if (ownOnly && !own) return false",
            "if (own) rememberInvitations(event.id, record)", "calendarEventSyncDao.upsert(SentCreate.mappingOf(account.name, rowId, record, event))",
            "writeSyncIdBack(provider, account, rowId, event.id)"
        )
        val api = squash(File("src/main/java/me/proton/sync/api/ProtonApiClient.kt").readText())
        assertTrue(api.contains(
            "@GET(\"calendar/v1/{calendarId}/events\") suspend fun getCalendarEventsByUid( @Tag accountName: String, " +
                "@Path(\"calendarId\") calendarId: String, @Query(\"UID\") uid: String, @Query(\"Page\") page: Int, @Query(\"PageSize\") pageSize: Int )"
        ))
    }

    @Test
    fun `an event whose look throws waits by itself, and ends no sync`() {
        // An event of Proton's answer without its parts: Gson leaves null what Kotlin takes for a list, and the match reads it.
        val bare = Gson().fromJson("{\"ID\":\"bare\",\"UID\":\"$UID\",\"IsOrganizer\":1}", CalendarEventDetail::class.java)
        assertThrows(NullPointerException::class.java) {
            SentCreate.find(record(), listOf(bare), { e -> e.sharedEvents.firstOrNull { it.type == 2 }?.data }) { false }
        }
        // Every step of one event is inside its own try, and what it throws leaves the event waiting as one Proton could not be
        // asked for: thrown out of performCalendarSync, it ended this sync and every later one (R12-REV-4).
        val link = body("private fun linkSentCreates(")
        inOrder(
            link, "for (row in rows) try {", "val mapping = runBlocking { calendarEventSyncDao.getByAndroidId(account.name, row.id) }",
            "eventsOfUid(account, row.id, record, syncResult)", "linkCreated(account, provider, row.id, record, events",
            "} catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {", "waiting++",
            "row.record?.let { runNotes?.awaitCreate(row.id, it) }",
            "uploadThrew(account, syncResult, row.id, \"Could not upload an event to Proton: \${e.message}\", e) }", "if (waiting > 0)"
        )
        assertEquals("nothing of an event before its try", 1, Regex("for \\(row in rows\\)").findAll(link).count())
    }

    @Test
    fun `a create is noted before it goes out, once, and its answer settles the note`() {
        val create = body("private suspend fun uploadCreateEvent(")
        inOrder(
            create, "val payload = buildCreatePayload(", "val sent = noteCreateSent(",
            "val response = sendCreate(account, provider, androidEventId, sent, CalendarEventSyncRequest(memberId = memberId, events = listOf(syncOp)))",
            "if (createNotTaken(account, provider, androidEventId, sent, response.code(), op.code, syncResult)) return UploadOutcome.RETRY",
            "val gaveUp = handleUploadOpRejection(",
            // The invitations it owes, the mapping, the row's id with which the note goes, and only then the emails.
            "rememberInvitations(createdProtonEventId, sent)", "calendarEventSyncDao.upsert(", "writeSyncIdBack(", "sendCreateInvites(",
            "val errorBody = response.errorBody()?.string()",
            "if (createNotTaken(account, provider, androidEventId, sent, response.code(), ProtonApiError.parse(errorBody)?.first, syncResult)) { return UploadOutcome.RETRY }",
            "if (!retireRefusedUpload("
        )
        // Only a create: an update or a deletion may go again, and says afterwards that it did (UnansweredAttempt).
        assertEquals(1, Regex(Regex.escape("apiClient.createCalendarEvent(account.name, sent.calendarId, request, SendOnce)")).findAll(code(adapter)).count())
        assertFalse(create, create.contains("apiClient.syncCalendarEvents("))
        assertTrue(body("private fun writeSyncIdBack(").contains("putNull(SentCreate.COLUMN)"))
        val send = body("private suspend fun sendCreate(")
        assertTrue(send, send.contains(
            "if (SentUpdate.countOf(sent.digests) == 1 && DefaultCalendarChoices.nothingSent(e)) { SentCreate.forget(provider, account, rowId, TAG) }"
        ))
        assertTrue(send, send.trimEnd().endsWith("throw e"))
        val refused = body("private fun createNotTaken(")
        inOrder(
            refused, "if (SentCreate.keptAfter(httpCode)) return false", "if (protonCode == SentCreate.ALREADY_EXISTS) {",
            "val events = eventsOfUid(account, rowId, sent, syncResult) ?: return true",
            "if (linkCreated(account, provider, rowId, sent, events, ownOnly = true)) {", "return true",
            "SentCreate.forget(provider, account, rowId, TAG)", "return false"
        )
        val note = body("private fun noteCreateSent(")
        assertTrue(note, note.contains(
            "digests = SentUpdate.adding( SentCreate.sentBefore(provider, rowId, calendarId, row.uid2445), " +
                "SentUpdate.digestOf(payload.syncOp.event?.sharedEventContent).orEmpty() )"
        ))
        assertTrue(note, note.contains("fingerprint = row.asRead.fingerprint, guestFingerprint = row.asRead.guestFingerprint(guestOwnAddresses(account.name)),"))
        // Whom the create mails, as it decides it itself.
        assertTrue(note, note.contains("val mails = !suppressAttendeeEmails &&"))
        assertTrue(note, note.contains("getBoolean(SyncPreferences.sendCalendarInvitesKey(account.name), false)"))
    }

    @Test
    fun `an event that waits for the question neither goes up nor away, and nothing comes down beside it`() {
        val hold = body("private fun uploadHold(")
        inOrder(hold, "if (mapping == null && runNotes?.awaitsCreate(androidEventId) == true) return UploadOutcome.RETRY", "RepairHold.waitsForDownload(")
        inOrder(body("private fun dropUnsyncedTombstone("), "if (runNotes?.awaitsCreate(rowId) == true) return", "provider.delete(")
        assertTrue(body("private suspend fun uploadDeletedRow(").contains("dropUnsyncedTombstone(account, provider, row.androidEventId, tombstoneCount)"))
        inOrder(
            body("private fun classifyLocalCollision("),
            "if (existing == null && leftForItsCreate(account, calInfo, event)) return LocalCollision.SKIP_EVENT", "return LocalCollision.APPLY_SERVER"
        )
        // The calendar is looked at again at the next sync.
        val left = body("private fun leftForItsCreate(")
        assertTrue(left, left.contains("removalRetryCalendars.add(removalRetryKey(account.name, calInfo.id))"))
        for (helper in listOf(
            "linkSentCreates", "eventsOfUid", "linkCreated", "rememberInvitations", "leftForItsCreate", "noteCreateSent",
            "createNotTaken", "dropUnsyncedTombstone"
        )) {
            assertTrue(adapter.contains("private fun $helper("))
            assertFalse("suspend, so the callers would grow", adapter.contains("suspend fun $helper("))
        }
        // A column no calendar app can write, and none of the app's others.
        assertEquals("sync_data8", SentCreate.COLUMN)
        assertFalse(SentCreate.COLUMN in listOf(GuestExclusions.MARK_COLUMN, ResyncFingerprint.STAMP_COLUMN))
        assertFalse("so a create leaves a full re-sync's row as prepared", SentCreate.COLUMN in EventConflictGuard.SHARED_COLUMNS)
    }

    /**
     * A calendar app's copy that kept the original's UID, which Proton refuses (2.2.13, B-126). Since 2.3.2 (B-052) a series too, such as the new half
     * of "this and following" where the calendar app clones the row: that half never reached Proton, while the old one ended there.
     */
    @Test
    fun `a refused copy of an event or a series gets a UID of its own, an occurrence or a series with changed dates does not`() {
        val none = listOf<String?>(null, null, null)
        assertTrue(SentCreate.takesUidOfItsOwn(none, 0))
        assertTrue(SentCreate.takesUidOfItsOwn(listOf("", null, ""), 0))
        for (at in 0..2) assertFalse("$at", SentCreate.takesUidOfItsOwn(none.toMutableList().also { it[at] = "x" }, 0))
        assertFalse(SentCreate.takesUidOfItsOwn(none, 1))
        assertFalse(SentCreate.takesUidOfItsOwn(none, null))
        // The rule of a row does not ask whether it repeats, nor for its deleted dates, which go up in its own EXDATE.
        val own = squash(code(body("private fun givesCopyItsOwnUid(")))
        assertTrue(own, own.contains("${'$'}{CalendarContract.Events.STATUS} IS NULL OR ${'$'}{CalendarContract.Events.STATUS} != ?)"))
        assertTrue(own, own.contains("arrayOf(CalendarContract.Events.ORIGINAL_ID, CalendarContract.Events.ORIGINAL_SYNC_ID, CalendarContract.Events._SYNC_ID)"))
        val refused = squash(code(body("private fun createNotTaken(")))
        assertTrue(refused, refused.indexOf("linkCreated(account, provider, rowId, sent, events, ownOnly = true)") in 0 until refused.indexOf("if (givesCopyItsOwnUid(account, provider, rowId, events)) {"))
    }
}
