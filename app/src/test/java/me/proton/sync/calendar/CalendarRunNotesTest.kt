package me.proton.sync.calendar

import me.proton.sync.SyncScheduling
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * An event edited on the phone while a calendar sync brings Proton's version of it down keeps that edit, an edit of an event
 * whose newer version this sync did not bring waits instead of replacing it, and a run Android started asks for the sync of
 * an edit made while it ran (CalendarRunNotes, 2.2.10, round 11). Through round 10 the first edit was written over, its
 * DIRTY flag cleared, the second went up over Proton's change without a question, and the third waited for the next
 * scheduled sync. The replays keep the provider's rows and the mappings in maps. Made-up ids and values only.
 */
class CalendarRunNotesTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val SCHEDULING = "src/main/java/me/proton/sync/SyncScheduling.kt"
        const val NOTES = "src/main/java/me/proton/sync/calendar/CalendarRunNotes.kt"
        const val CAL = "made-up-calendar"
        const val UID = "made-up-uid@example.test"
        const val ANN = "ann@example.test"
        const val BEN = "ben@example.test"
        const val CY = "cy@example.test"
        val GUESTS = setOf(ANN, BEN)
        val OWN = setOf("me@example.test")
    }

    private fun source(path: String): String = File(path).readText().replace("\r\n", "\n")

    private val adapter: String by lazy { source(ADAPTER) }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String, text: String = adapter): String {
        assertTrue("$signature not found", text.contains(signature))
        return squash(code(text.substringAfter(signature).substringBefore("\n    }\n")))
    }

    // ---- Which events are the ones the phone has ---------------------------------------------------------------------------

    @Test
    fun `an event is current once its listing covered it and its newest version came down`() {
        val notes = CalendarRunNotes()
        // A whole listing (all events, or a small calendar): two events fetched, one of them could not be.
        notes.listed(CAL, covered = null, onProton = null, fetched = listOf("fetched", "failed"))
        assertTrue("not changed since", notes.isCurrent(CAL, "unchanged"))
        assertFalse("fetched, not written yet", notes.isCurrent(CAL, "fetched"))
        notes.taken(CAL, "fetched")
        assertTrue(notes.isCurrent(CAL, "fetched"))
        assertFalse("its request failed", notes.isCurrent(CAL, "failed"))
        // A calendar this run never listed (its keys did not load, its listing failed) says nothing of its events.
        assertFalse(notes.isCurrent("another-made-up-calendar", "unchanged"))
        notes.taken("another-made-up-calendar", "unchanged")
        assertFalse(notes.isCurrent("another-made-up-calendar", "unchanged"))
    }

    @Test
    fun `of a Custom range only the events its window covered are current, and one gone from Proton`() {
        val notes = CalendarRunNotes()
        notes.listed(CAL, covered = setOf("inside", "changed"), onProton = setOf("inside", "changed", "outside", "refreshed"), fetched = listOf("changed", "refreshed"))
        assertTrue(notes.isCurrent(CAL, "inside"))
        assertFalse(notes.isCurrent(CAL, "changed"))
        // Outside the range nothing said whether Proton changed it: its edit reads Proton's copy first.
        assertFalse(notes.isCurrent(CAL, "outside"))
        // One the run fetched by id all the same (OutOfWindowRefresh) is covered by that.
        assertFalse(notes.isCurrent(CAL, "refreshed"))
        notes.taken(CAL, "refreshed")
        assertTrue(notes.isCurrent(CAL, "refreshed"))
        // Deleted on Proton: the deletion rules' own case, with nothing newer to lose.
        assertTrue(notes.isCurrent(CAL, "gone"))
        // Without Proton's whole list nothing is known of one outside.
        val blind = CalendarRunNotes()
        blind.listed(CAL, covered = setOf("inside"), onProton = null, fetched = emptyList())
        assertTrue(blind.isCurrent(CAL, "inside"))
        assertFalse(blind.isCurrent(CAL, "outside"))
    }

    @Test
    fun `whether Proton has an event is told by a whole list of its calendar alone`() {
        val notes = CalendarRunNotes()
        assertNull("not listed", notes.onProton(CAL, "any"))
        notes.listed(CAL, covered = null, onProton = setOf("there"), fetched = listOf("there"))
        assertEquals(true, notes.onProton(CAL, "there"))
        assertEquals(false, notes.onProton(CAL, "gone"))
        assertNull(notes.onProton("another-made-up-calendar", "gone"))
        // A window lists its own events only, and an unchanged-skip lists none.
        val window = CalendarRunNotes().also { it.listed(CAL, covered = setOf("there"), onProton = null, fetched = emptyList()) }
        assertNull(window.onProton(CAL, "gone"))
        val quiet = CalendarRunNotes().also { it.unchanged(CAL, givenUp = emptySet(), whole = true) }
        assertNull(quiet.onProton(CAL, "gone"))
    }

    @Test
    fun `a calendar that took its unchanged-skip has every event but the ones the download gave up on`() {
        val notes = CalendarRunNotes()
        notes.unchanged(CAL, givenUp = setOf("given-up"), whole = true)
        assertTrue(notes.isCurrent(CAL, "any"))
        assertFalse(notes.isCurrent(CAL, "given-up"))
        // Of a large calendar in a Custom range nothing says which events its last download covered.
        val range = CalendarRunNotes()
        range.unchanged(CAL, givenUp = setOf("given-up"), whole = false)
        assertFalse(range.isCurrent(CAL, "any"))
        assertFalse(range.isCurrent(CAL, "given-up"))
        assertTrue(range.givenUp(CAL, "given-up", marked = false))
        assertFalse(range.givenUp(CAL, "any", marked = false))
    }

    @Test
    fun `an event is given up once its failures no longer fail the sync, or when no key opens it`() {
        val notes = CalendarRunNotes()
        notes.listed(CAL, covered = null, onProton = null, fetched = listOf("failed", "refused"))
        // A failure that passes, or one of the first three: the next sync tries the event again.
        assertFalse(notes.givenUp(CAL, "failed", marked = false))
        assertFalse(notes.isCurrent(CAL, "failed"))
        notes.gaveUp(CAL, "refused")
        assertTrue(notes.givenUp(CAL, "refused", marked = false))
        // A mark asks for a download that this run made or is still to come: nothing says that it cannot be taken.
        assertFalse(notes.givenUp(CAL, "failed", marked = true))
        // In a calendar nothing has changed in since, that download is over: the event did not decrypt then.
        val quiet = CalendarRunNotes()
        quiet.unchanged(CAL, givenUp = emptySet(), whole = true)
        assertTrue(quiet.givenUp(CAL, "undecryptable", marked = true))
        assertFalse(quiet.givenUp(CAL, "changed-just-now", marked = false))
        // A calendar this run could not list says nothing.
        assertFalse(notes.givenUp("another-made-up-calendar", "refused", marked = true))
        notes.gaveUp("another-made-up-calendar", "refused")
        assertFalse(notes.givenUp("another-made-up-calendar", "refused", marked = false))
    }

    // ---- Replays ------------------------------------------------------------------------------------------------------------

    /** The provider's side of one event row; [guests]: its attendee rows but the user's own. */
    private class Row(
        var title: String, var reminders: String = "1:15", var dirty: Boolean = false, var mutators: String? = null,
        var guests: Set<String> = GUESTS
    ) {
        fun shared(): List<String?> = listOf(title, null, null, "1766300400000", "1766304000000", null, "0", null, null, null, "Europe/Berlin", "1", "0")
        fun editByAnApp(change: Row.() -> Unit) { change(); dirty = true; mutators = "com.example.calendar" }
    }

    /**
     * One event's download as writeFetchedEventRows does it: [dirtyAtRead] the calendar's read of its changed rows, the write
     * refused by the batch's own look at the row (CalendarRunNotes.noEditOf) when it holds an edit by then.
     */
    private fun download(row: Row, dirtyAtRead: Boolean, proton: String, notes: CalendarRunNotes, rowId: Long): Boolean {
        if (!dirtyAtRead && row.dirty) {
            notes.edited(rowId)
            return false
        }
        row.title = proton
        row.dirty = false
        row.mutators = null
        return true
    }

    @Test
    fun `an edit saved after the calendar's rows were read is not written over, and the next sync asks`() {
        val notes = CalendarRunNotes()
        val row = Row("Made-up title")
        val recorded = EventConflictGuard.fingerprintOf(row.shared())
        notes.listed(CAL, covered = null, onProton = null, fetched = listOf("event"))
        val dirtyAtRead = row.dirty
        row.editByAnApp { title = "Edited on the phone" }
        assertFalse(download(row, dirtyAtRead, "Edited on Proton", notes, rowId = 7L))
        assertEquals("Edited on the phone", row.title)
        assertTrue(row.dirty)
        // This run's upload leaves it, though it finds the row changed; and the event is not the one the phone has.
        notes.uploading(mapOf(7L to false))
        assertTrue(notes.editedMeanwhile(7L))
        assertFalse(notes.editedMeanwhile(8L))
        assertFalse(notes.isCurrent(CAL, "event"))
        // The next sync, whose read finds the row changed: a shared edit is a collision, a reminder's merges.
        assertEquals(EventConflictGuard.Resolution.CONFLICT, EventConflictGuard.classify(recorded, EventConflictGuard.fingerprintOf(row.shared())))
        val reminder = Row("Made-up title").also { it.editByAnApp { reminders = "1:60" } }
        assertEquals(EventConflictGuard.Resolution.PERSONAL_ONLY, EventConflictGuard.classify(recorded, EventConflictGuard.fingerprintOf(reminder.shared())))
        // Without an edit it comes down as ever.
        val quiet = Row("Made-up title")
        assertTrue(download(quiet, dirtyAtRead = false, "Edited on Proton", CalendarRunNotes(), 9L))
        assertEquals("Edited on Proton", quiet.title)
    }

    @Test
    fun `an edit of an event whose newer version did not come down reads Proton's copy, and waits when that is newer`() {
        val notes = CalendarRunNotes()
        notes.listed(CAL, covered = null, onProton = null, fetched = listOf("failed", "written"))
        notes.taken(CAL, "written")
        fun fromCache(eventId: String, syncTag: String? = null) = UpdateCache.usable(
            cachedIsOrganizer = 1, sharedKeyPacketKnown = true, organizerLineKnown = true, carryOverKnown = true, keepMine = false,
            recurrenceIdKnown = true, current = syncTag != EventRetimePlanner.RETIME_TAG && notes.isCurrent(CAL, eventId)
        )
        assertTrue(fromCache("written"))
        assertFalse(fromCache("failed"))
        // One no key opened, marked by the run that could not bring it down: also after a run that skipped the calendar.
        assertFalse(fromCache("written", syncTag = EventRetimePlanner.RETIME_TAG))
        // What the read shows then decides: Proton changed it after the version the edit was made to, or did not.
        // (UpdateCache.meets: what becomes of the edit then.)
        assertTrue(UpdateCache.newerOnProton(changeTime = 200, recorded = 100))
        assertFalse(UpdateCache.newerOnProton(changeTime = 100, recorded = 100))
        // The mark brings it down at the next sync, from outside a Custom range too.
        val mapping = me.proton.sync.db.entities.CalendarEventSyncEntity(
            accountName = "made-up", protonCalendarId = CAL, protonEventId = "failed", androidEventId = 7L, lastModified = 100,
            sequence = 0, syncTag = EventRetimePlanner.RETIME_TAG
        )
        val far = OutOfWindowRefresh.Row(7L, dtStart = 10_000, dtEnd = 20_000, lastDate = 20_000, series = false, deleted = false)
        val picked = OutOfWindowRefresh.pick(
            listOf(mapping), windowIds = emptySet(), allTimeIds = setOf("failed"), rows = mapOf(7L to far),
            windowStartMillis = 1_766_000_000_000, windowEndMillis = 1_767_000_000_000
        )
        assertEquals(listOf("failed"), picked.ids)
    }

    // ---- An event whose newer version did not come down (review finding R11-REV-3) ---------------------------------------------

    /**
     * An own event changed on Proton, over the syncs that follow, as the adapter runs them ([sync]: the listing or the
     * unchanged-skip, the write, and meetsNewerCopy once the phone's change is to go up), with the real rules. [reach]: what
     * becomes of Proton's version on the way to the phone. [guestsRecorded]: false for an event 2.2.9 synced last, whose
     * mapping has no guest baseline yet; [protonGuests]: the guests that version has.
     */
    private class ChangedOnProton(
        private val reach: Reach, guestsRecorded: Boolean = true, var protonGuests: Set<String> = GUESTS
    ) {
        /**
         * The provider refuses it for good, no key of the account opens it, it lies outside a large calendar's Custom range, or
         * it comes down with the next listing as any other does.
         */
        enum class Reach { REFUSED, UNDECRYPTABLE, OUTSIDE, INSIDE }

        val row = Row("Made-up title")
        /** An occurrence of it, deleted on the phone, waits to go up. */
        var occurrence = false
        /** An update of it went to Proton without an answer, and what Proton has is not that update. */
        var unanswered = false
        private val recorded = EventConflictGuard.fingerprintOf(row.shared())
        private var recordedGuests = if (guestsRecorded) GuestBaseline.of(row.guests, OWN) else null
        private val version = 1
        private var onPhone = 0
        private var cursorSaved = false
        private var strikes = 0
        private var marked = false
        var held = false
            private set
        var listings = 0
            private set
        var questions = 0
            private set
        var ownPartsSent = 0
            private set
        var uploadsFailed = 0
            private set
        /** The run ended with a change that only another sync's download lets go up. */
        var waitsForDownload = false
            private set

        fun sync(): ChangedOnProton = also {
            val notes = CalendarRunNotes()
            if (cursorSaved) {
                notes.unchanged(CAL, if (strikes > 0) setOf(EVENT) else emptySet(), whole = reach != Reach.OUTSIDE)
            } else {
                listings++
                download(notes)
            }
            waitsForDownload = false
            if (held || !(row.dirty || occurrence)) return@also
            val newer = UpdateCache.newerOnProton(version.toLong(), onPhone.toLong())
            assertFalse("never over a newer copy without reading it", newer && !marked && notes.isCurrent(CAL, EVENT))
            if (!newer) {
                protonGuests = row.guests
                row.dirty = false
                occurrence = false
                return@also
            }
            val givenUp = notes.givenUp(CAL, EVENT, marked)
            if (!givenUp) {
                marked = true
                cursorSaved = false
            }
            val edited = row.dirty
            val ownPartOnly = !edited || personal()
            if (edited && ownPartOnly) {
                ownPartsSent++
                row.dirty = false
            }
            when (UpdateCache.meets(ownPartOnly, occurrences = !edited || occurrence, givenUp)) {
                UpdateCache.NewerCopy.ASK -> ask()
                UpdateCache.NewerCopy.WAIT -> notes.awaitsDownload()
                UpdateCache.NewerCopy.STUCK -> uploadsFailed++
                UpdateCache.NewerCopy.OWN_PART -> Unit
            }
            waitsForDownload = notes.downloadAwaited
        }

        /** A sync, started by the user or not ([manual]), and the ones it asks for (SyncScheduling.followUpOf): how many ran. */
        fun syncAndFollowUps(manual: Boolean): Int {
            var ran = 0
            do {
                val followUp = ran > 0
                sync()
                ran++
                // What was asked for is a request of the same kind: a user's run by a user's, which runs with automatic sync off.
                val how = if (waitsForDownload) SyncScheduling.followUpOf(manual, followUp) else SyncScheduling.FollowUp.NONE
                assertTrue("$how", how == SyncScheduling.FollowUp.NONE || manual == (how == SyncScheduling.FollowUp.USERS))
            } while (how != SyncScheduling.FollowUp.NONE)
            return ran
        }

        private fun download(notes: CalendarRunNotes) {
            // A window that does not list the event brings it only once it is marked (OutOfWindowRefresh).
            val fetched = reach != Reach.OUTSIDE || marked
            notes.listed(CAL, covered = if (reach == Reach.OUTSIDE) setOf("inside") else null, onProton = null, fetched = if (fetched) listOf(EVENT) else emptyList())
            cursorSaved = true
            if (!fetched) return
            if (held) return
            if (row.dirty && !personal()) return ask()
            when (reach) {
                Reach.OUTSIDE, Reach.INSIDE -> {
                    onPhone = version
                    marked = false
                    row.guests = protonGuests
                    recordedGuests = GuestBaseline.of(row.guests, OWN)
                    notes.taken(CAL, EVENT)
                }
                Reach.UNDECRYPTABLE -> {
                    marked = true
                    notes.gaveUp(CAL, EVENT)
                }
                Reach.REFUSED -> if (EventDownloadFailures.failsRun(++strikes)) cursorSaved = false else notes.gaveUp(CAL, EVENT)
            }
        }

        /** changedPersonallyOnly: the shared fields and, as withGuestEdits looks at them, the guests. */
        private fun personal(): Boolean {
            val shared = EventConflictGuard.classify(recorded, EventConflictGuard.fingerprintOf(row.shared()))
            val phone = RepairHold.guests(row.guests, OWN)
            val edited = if (recordedGuests == null) {
                unanswered || !GuestBaseline.areProtons(phone, protonGuests.map { attendeeToken(UID, it) }, OWN, listOf(UID))
            } else GuestBaseline.editedOnPhone(recordedGuests, GuestBaseline.of(row.guests, OWN), organises = true)
            return GuestBaseline.resolve(shared, edited) == EventConflictGuard.Resolution.PERSONAL_ONLY
        }

        private fun ask() {
            held = true
            questions++
        }

        fun syncs(n: Int): ChangedOnProton = also { repeat(n) { sync() } }

        private companion object {
            const val EVENT = "made-up-event"
        }
    }

    private val unreachable = listOf(ChangedOnProton.Reach.REFUSED, ChangedOnProton.Reach.UNDECRYPTABLE)

    @Test
    fun `a reminder of an event the phone cannot take goes up at once, and the calendar is not downloaded for it again`() {
        for (reach in unreachable) {
            val event = ChangedOnProton(reach).syncs(4)
            val listings = event.listings
            event.row.editByAnApp { reminders = "1:60" }
            event.sync()
            assertEquals("$reach", 1, event.ownPartsSent)
            assertFalse("$reach: settled", event.row.dirty)
            event.syncs(5)
            assertEquals("$reach", 1, event.ownPartsSent)
            assertEquals(0, event.questions)
            // Until this finding: still waiting after six syncs, each of which downloaded the whole calendar.
            assertEquals("$reach", listings, event.listings)
        }
    }

    @Test
    fun `a title of an event the phone cannot take is asked about at once, and once`() {
        for (reach in unreachable) {
            val event = ChangedOnProton(reach).syncs(4)
            val listings = event.listings
            event.row.editByAnApp { title = "Edited on the phone" }
            event.sync()
            assertEquals("$reach", 1, event.questions)
            assertTrue("$reach: both versions stay until the answer", event.held && event.row.dirty)
            event.syncs(5)
            assertEquals("$reach", 1, event.questions)
            assertEquals("$reach", listings, event.listings)
            assertEquals(0, event.ownPartsSent)
        }
    }

    @Test
    fun `an occurrence deleted of a series the phone cannot take is a change that could not be saved, told like any`() {
        for (reach in unreachable) {
            val event = ChangedOnProton(reach).syncs(4)
            val listings = event.listings
            event.occurrence = true
            event.syncs(6)
            // Three syncs fail with the reason, then the lasting notice names the series (EventUploadRefusals).
            assertEquals("$reach", 6, event.uploadsFailed)
            assertEquals("$reach", listings, event.listings)
            // No question: neither answer has anything of the series' own row to act on.
            assertEquals(0, event.questions)
            assertTrue(event.occurrence)
            // Its reminder changed besides goes up all the same.
            event.row.editByAnApp { reminders = "1:60" }
            event.sync()
            assertEquals("$reach", 1, event.ownPartsSent)
        }
    }

    @Test
    fun `outside a Custom range nothing waits for a next sync that Manual only leaves to the user`() {
        fun outside() = ChangedOnProton(ChangedOnProton.Reach.OUTSIDE).sync()
        val reminder = outside()
        reminder.row.editByAnApp { reminders = "1:60" }
        reminder.sync()
        assertEquals(1, reminder.ownPartsSent)
        assertFalse(reminder.row.dirty)
        // Marked, so the next sync brings Proton's version down, once.
        val listings = reminder.listings
        reminder.syncs(4)
        assertEquals(listings + 1, reminder.listings)
        assertEquals(1, reminder.ownPartsSent)

        val title = outside()
        title.row.editByAnApp { this.title = "Edited on the phone" }
        assertEquals(1, title.sync().questions)
        assertTrue(title.held)

        // A deleted occurrence goes on top of Proton's version, which only a download brings: the run asks for one.
        val series = outside()
        series.occurrence = true
        assertTrue(series.sync().waitsForDownload)
        assertTrue(series.occurrence)
        assertFalse(series.sync().waitsForDownload)
        assertFalse("excluded from Proton's version", series.occurrence)
        assertEquals(0, series.questions + series.uploadsFailed)
    }

    @Test
    fun `whatever started the sync that meets a newer copy, a deleted occurrence goes up without another tap`() {
        // The user's sync, with Android's automatic sync off (review finding R11FIX-REV-3): it reported success, asked for
        // nothing, and Proton and the guests kept the occurrence until the next tap. Android's upload sync, or a scheduled one.
        for (manual in listOf(true, false)) {
            val series = ChangedOnProton(ChangedOnProton.Reach.OUTSIDE).sync()
            series.occurrence = true
            assertEquals("manual $manual: that sync and one more", 2, series.syncAndFollowUps(manual))
            assertFalse("excluded from Proton's version", series.occurrence)
            // Nothing else is asked for once it is there, nor for an edit that waits for nothing.
            series.row.editByAnApp { reminders = "1:60" }
            assertEquals(1, series.syncAndFollowUps(manual))
        }
        // One the phone cannot take waits for no download: no sync is asked for in vain.
        for (reach in unreachable) {
            val stuck = ChangedOnProton(reach).syncs(4)
            stuck.occurrence = true
            assertEquals("$reach", 1, stuck.syncAndFollowUps(manual = true))
            assertEquals("$reach", 1, stuck.uploadsFailed)
        }
    }

    @Test
    fun `a sync that was asked for asks for no other`() {
        assertEquals(SyncScheduling.FollowUp.USERS, SyncScheduling.followUpOf(manual = true, followUp = false))
        assertEquals(SyncScheduling.FollowUp.ORDINARY, SyncScheduling.followUpOf(manual = false, followUp = false))
        for (manual in listOf(true, false)) {
            assertEquals(SyncScheduling.FollowUp.NONE, SyncScheduling.followUpOf(manual, followUp = true))
        }
    }

    // ---- An event 2.2.9 synced last, whose guests no sync has recorded (review finding R11FIX-REV-1) -------------------------

    /** Such an event, Proton's newer version of it met by the upload of the next sync, or by its download ([ChangedOnProton.Reach.INSIDE]). */
    private fun lastSyncedByAnOlderVersion(reach: ChangedOnProton.Reach, protonGuests: Set<String> = GUESTS): ChangedOnProton =
        ChangedOnProton(reach, guestsRecorded = false, protonGuests = protonGuests).also {
            if (reach in unreachable) it.syncs(4) else if (reach == ChangedOnProton.Reach.OUTSIDE) it.sync()
        }

    @Test
    fun `a guest changed on the phone is asked about although no sync has recorded the guests`() {
        for (reach in ChangedOnProton.Reach.entries) {
            for (edited in listOf(GUESTS + CY, setOf(ANN), setOf(ANN, CY), emptySet())) {
                val event = lastSyncedByAnOlderVersion(reach)
                event.row.editByAnApp { guests = edited }
                event.syncs(6)
                // Before that finding: the reminders went up alone, the mark went, and the next download took the guest off
                // the phone (or, inside the range, the download did it at once). Nobody was asked, nobody invited.
                assertEquals("$reach $edited", 1, event.questions)
                assertTrue("$reach $edited: both versions stay until the answer", event.held && event.row.dirty)
                assertEquals("$reach", edited, event.row.guests)
                assertEquals("$reach", GUESTS, event.protonGuests)
                assertEquals("$reach", 0, event.ownPartsSent)
            }
        }
    }

    @Test
    fun `a reminder of such an event still goes up without a question, unless Proton's guests are others`() {
        for (reach in unreachable + ChangedOnProton.Reach.OUTSIDE) {
            val event = lastSyncedByAnOlderVersion(reach)
            event.row.editByAnApp { reminders = "1:60" }
            event.syncs(6)
            assertEquals("$reach", 0, event.questions)
            assertEquals("$reach", 1, event.ownPartsSent)
            assertFalse("$reach", event.row.dirty)
        }
        val inside = lastSyncedByAnOlderVersion(ChangedOnProton.Reach.INSIDE)
        inside.row.editByAnApp { reminders = "1:60" }
        inside.sync()
        assertEquals(0, inside.questions)
        assertFalse("Proton's version came down, and the reminder went up on top of it", inside.row.dirty)
        // A guest added in Proton web, or one an update without an answer took there: nothing tells it from one the phone
        // removed or added, so the user is asked, once.
        for (reach in ChangedOnProton.Reach.entries) {
            val changedThere = lastSyncedByAnOlderVersion(reach, protonGuests = GUESTS + CY)
            // The one outside the range came down before Proton changed it: its sync above recorded nothing of it.
            changedThere.row.editByAnApp { reminders = "1:60" }
            assertEquals("$reach", 1, changedThere.syncs(3).questions)
            val unanswered = lastSyncedByAnOlderVersion(reach).also { it.unanswered = true }
            unanswered.row.editByAnApp { reminders = "1:60" }
            assertEquals("$reach", 1, unanswered.syncs(3).questions)
        }
        // With a record that edit is told apart as before, whatever Proton did to the guests.
        val recorded = ChangedOnProton(ChangedOnProton.Reach.OUTSIDE, protonGuests = GUESTS + CY).sync()
        recorded.row.editByAnApp { reminders = "1:60" }
        assertEquals(0, recorded.sync().questions)
        assertEquals(1, recorded.ownPartsSent)
    }

    // ---- The sync of an edit made while Android's own ran --------------------------------------------------------------------

    @Test
    fun `a run leaves an edit when a row changed while it worked on it, or after its upload had looked`() {
        val notes = CalendarRunNotes()
        fun leaves(vararg pending: Long) = notes.leavesEdit(pending.associateWith { false }) { _, _ -> false }
        // Before the upload looked nothing is known to be left: a run that ended there failed, or had nothing to send.
        assertFalse(leaves(1L))
        notes.uploading(mapOf(1L to false, 2L to false, 4L to true))
        // Still waiting, though the upload took it: a question open, a refusal.
        assertFalse(leaves(1L, 2L))
        assertFalse(leaves())
        // Edited while it went up (clearSentEdit), and one edited or made after the look.
        assertTrue(leaves(1L, 3L))
        notes.edited(2L)
        assertTrue(leaves(2L))
        assertFalse("sent after all", leaves(1L))
        // Deleted since the look, or already then (its deletion did not go through, or waits for a question).
        assertTrue(notes.leavesEdit(mapOf(1L to true)) { _, _ -> false })
        assertFalse(notes.leavesEdit(mapOf(4L to true)) { _, _ -> false })
        // An edit found in the download counts whether or not an upload looked.
        assertTrue(CalendarRunNotes().also { it.edited(5L) }.leavesEdit(mapOf(5L to false)) { _, _ -> false })
        // A change that waits for a version only the next sync's download brings has a rule of its own (SyncScheduling.followUpOf).
        assertFalse(notes.downloadAwaited)
        assertTrue(CalendarRunNotes().also { it.awaitsDownload() }.downloadAwaited)
    }

    @Test
    fun `an edit that corrects a version Proton has just refused is one the run leaves`() {
        // The refused row stays pending with its flag, so no settle looked at it again; what it holds now tells.
        val notes = CalendarRunNotes()
        notes.uploading(mapOf(1L to false, 2L to false))
        val refused = EventAsRead(listOf("Made-up title Proton refuses"))
        notes.sending(1L, refused)
        var now = refused
        fun leaves() = notes.leavesEdit(mapOf(1L to false, 2L to false)) { rowId, read ->
            assertEquals("only a row the upload took up is read again", 1L, rowId)
            read.changedSince(now, EventAsRead.Sends.EVENT, emptySet()).isNotEmpty()
        }
        assertFalse(leaves())
        now = EventAsRead(listOf("Made-up title, corrected"))
        assertTrue(leaves())
    }

    @Test
    fun `an event edited again once its own upload was settled is one the run leaves`() {
        // Five events changed on the phone, sent three at a time, then their emails: the first is done and clean while the run
        // still works on the others (review finding R11-REV-5). Edited then, its mark is back when the run ends, and Android has
        // dropped that edit's sync request, as its own upload sync was running.
        val notes = CalendarRunNotes()
        notes.uploading((1L..5L).associateWith { false })
        for (row in 1L..5L) notes.sending(row, EventAsRead(listOf("Made-up title $row")))
        fun leaves(vararg pending: Long) = notes.leavesEdit(pending.associateWith { false }) { rowId, _ ->
            assertTrue("a settled event is not read again, its values are not kept", rowId != 1L)
            false
        }
        notes.settled(1L)
        assertFalse("clean", leaves())
        assertTrue(leaves(1L))
        // One of the others refused meanwhile, or waiting for an answer, is no edit.
        assertFalse(leaves(2L))
        // Settled without a mark left, the others ask for nothing.
        for (row in 2L..5L) notes.settled(row)
        assertFalse(leaves())
        // The same for an occurrence cancelled on the phone that went up and is given back since.
        val clear = body("private fun clearCancelledRow(")
        assertTrue(clear, clear.contains("if (cleared > 0) { runNotes?.settled(rowId) } else { runNotes?.edited(rowId)"))
        assertTrue(body("private fun clearSentEdit(").contains("if (changed.isEmpty()) { runNotes?.settled(rowId) return true } runNotes?.edited(rowId)"))
    }

    @Test
    fun `only a run Android started for an edit asks, since only its request is dropped`() {
        // Android's upload sync carries nothing but the upload flag; every request of the app carries its own mark.
        assertTrue(SyncScheduling.androidsUploadSync(upload = true, appRequest = false))
        assertFalse(SyncScheduling.androidsUploadSync(upload = false, appRequest = false))
        assertFalse(SyncScheduling.androidsUploadSync(upload = false, appRequest = true))
        assertFalse(SyncScheduling.androidsUploadSync(upload = true, appRequest = true))
    }

    // ---- Notes read once ------------------------------------------------------------------------------------------------

    @Test
    fun `what the download wrote and what a series' update sent are each told once`() {
        val notes = CalendarRunNotes()
        notes.written(3L)
        assertTrue(notes.takeWritten(3L))
        assertFalse(notes.takeWritten(3L))
        val read = EventAsRead(listOf("Made-up series"))
        notes.sent(4L, read)
        assertSame(read, notes.takeSent(4L))
        assertNull(notes.takeSent(4L))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `the write over a row starts with a look at it, as the sync adapter, in the same batch`() {
        val look = body("fun noEditOf(", source(NOTES)) + body("private const val PENDING", source(NOTES))
        // As the sync adapter: a batch counts as the provider's caller by its first operation, and any other caller's
        // changes ask Android for an upload sync.
        assertTrue(look, look.contains(
            "ContentProviderOperation.newAssertQuery(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)) " +
                ".withSelection(\"\${CalendarContract.Events._ID} = ? AND \$PENDING\", arrayOf(rowId.toString())) .withExpectedCount(0) .build()"
        ))
        val write = body("private fun writeFetchedEventRows(")
        val guard = write.indexOf("if (effectiveExistingId != null && !deletedRow) {")
        val personal = write.indexOf(
            "if (preserveLocalDirty && existing != null && !changedPersonallyOnly(provider, account, event, existing, effectiveExistingId)) { " +
                "throw RowEditedMeanwhile(effectiveExistingId) }"
        )
        val first = write.indexOf("if (effectiveExistingId !in locallyDirtyIds) ops.add(0, CalendarRunNotes.noEditOf(account, effectiveExistingId))")
        val batch = write.indexOf("val results = applyToRow(provider, ops, effectiveExistingId)")
        assertTrue(write, guard >= 0 && personal > guard && first > personal && batch > first)
        assertTrue(write, write.indexOf("CalendarMapper.mapToAndroidOps(") in 0 until guard)
        // A refusal is the row's edit only when the row holds one; any other stays the event's failure.
        val apply = body("private fun applyToRow(")
        assertTrue(apply, apply.contains(
            "} catch (e: OperationApplicationException) { throw if (rowId != null && CalendarRunNotes.holdsEdit(provider, rowId) == true) RowEditedMeanwhile(rowId) else e"
        ))
        val leave = body("private fun leaveEditMadeMeanwhile(")
        assertTrue(leave, leave.contains("runNotes?.edited(rowId) ctx.retryCalendar.set(true)"))
        assertFalse("no failure of the event or the run", leave.contains("strikes") || leave.contains("numIoExceptions"))
    }

    @Test
    fun `every other write of a download into a clean row looks first too`() {
        assertTrue(body("private fun backfillMissingReminders(").contains("ops.add(CalendarRunNotes.noEditOf(account, androidEventId))"))
        val poll = body("private fun pollGuestStatuses(")
        val look = poll.indexOf("val ops = arrayListOf(CalendarRunNotes.noEditOf(account, androidEventId))")
        assertTrue(poll, look >= 0 && poll.indexOf("provider.applyBatch(ops)") > look)
        assertFalse(poll, poll.contains("provider.update("))
        // And no record is made of a row an app changed since it was written.
        val fetched = body("private fun buildFetchedMapping(")
        assertTrue(fetched, fetched.contains(
            "val written = rowBaseline(provider, androidEventId) " +
                "val editedSince = runNotes?.takeWritten(androidEventId) == true && editedByAnApp(provider, androidEventId) " +
                "val baseline = if (editedSince) null to null else written"
        ))
        val record = body("private fun recordGuestBaseline(")
        assertTrue(record, record.indexOf("if (editedByAnApp(provider, androidEventId)) return") in 0 until record.indexOf("prefs.edit().putStringSet(key, record)"))
        val state = body("private fun readPersonalState(")
        assertTrue("the event's flag is read last", state.indexOf("CalendarContract.Reminders.CONTENT_URI") in 0 until state.indexOf("CalendarContract.Events.DIRTY"))
    }

    @Test
    fun `the upload leaves those rows, and reads Proton's copy of an event this run did not find current`() {
        val rows = body("private suspend fun readDirtyRows(")
        val noted = rows.indexOf("runNotes?.uploading(dirtyRows.associate { it.androidEventId to (it.deleted == 1) })")
        val left = rows.indexOf("leaveRowsEditedDuringDownload(dirtyRows)")
        assertTrue(rows, noted >= 0 && left > noted && rows.indexOf("holdNewEventsFromOtherApps(") > left)
        assertTrue(body("private fun leaveRowsEditedDuringDownload(").contains("dirtyRows.removeAll { notes.editedMeanwhile(it.androidEventId) }"))
        val baseline = body("private suspend fun resolveUpdateBaseline(")
        assertTrue(baseline, baseline.contains(
            "existingEvent = eventDetailResponse.body()?.event if (existingEvent == null) { " +
                "updateReadFailed(account, syncResult, androidEventId, protonEventId, eventDetailResponse) return null } " +
                "serverSeconds = eventDetailResponse.headers().getDate(\"Date\")?.let { it.time / 1000 } " +
                "if (meetsNewerCopy(account, provider, existingMapping, existingEvent, androidEventId, row, parts, syncResult)) return null"
        ))
        val meets = body("private fun meetsNewerCopy(")
        assertTrue(meets, meets.contains("if (event == null || event.isOrganizer == 0 || event.sharedKeyPacket == null) return false"))
        assertTrue(meets, meets.contains("if (!UpdateCache.newerOnProton(event.changeTime, mapping.lastModified)) return false"))
        assertTrue(meets, meets.contains("if (EventConflictGuard.isLocalWins(context, account.name, event.id)) return false"))
        // Another download only where it can bring the event.
        assertTrue(meets, meets.contains(
            "val givenUp = runNotes?.givenUp(mapping.protonCalendarId, event.id, marked = mapping.syncTag == EventRetimePlanner.RETIME_TAG) == true " +
                "if (!givenUp) runBlocking { calendarEventSyncDao.setSyncTag(account.name, listOf(event.id), EventRetimePlanner.RETIME_TAG) " +
                "resetCalendarCursor(account, mapping.protonCalendarId) }"
        ))
        // The edit judged as the download's own check judges it; a clean row goes up for its deleted occurrences alone.
        assertTrue(meets, meets.contains(
            "val edited = isRowDirty(provider, rowId) " +
                "val ownPartOnly = !edited || changedPersonallyOnly(provider, account, event, mapping, rowId) " +
                "if (edited && ownPartOnly) sendOwnPartAlone(provider, account, mapping, event, rowId, row, parts, newer) " +
                "when (UpdateCache.meets(ownPartOnly, occurrences = !edited || parts.hasExtraExdates, givenUp)) {"
        ))
        val ask = meets.substringAfter("UpdateCache.NewerCopy.ASK -> {").substringBefore("UpdateCache.NewerCopy.WAIT -> {")
        assertTrue(ask, ask.indexOf("EventConflictGuard.hold(context, account.name, event.id)") in
            0 until ask.indexOf("notifyEventConflict(account, mapping.protonCalendarId, event, rowId, provider)"))
        assertTrue(ask, ask.contains("heldForAnswer(account) { listOf(rowId) + waitingOccurrences(provider, rowId).orEmpty() }"))
        assertTrue(meets, meets.substringAfter("UpdateCache.NewerCopy.WAIT -> {").contains("runNotes?.awaitsDownload()"))
        assertTrue(meets, meets.contains("reportUploadFailure(account, syncResult, rowId, UpdateCache.STUCK_REASON, noticeReason = null)"))
        assertTrue(meets, meets.trimEnd().endsWith("return true"))
        // The listing's notes, whichever way the calendar came down.
        assertTrue(body("private fun noteListed(").contains(
            // The flat path's listing is the calendar's whole one, as the windowed path's all-time ids are.
            "val whole = if (fetch.windowIds == null) fetch.serverEventIds else fetch.allTimeIds " +
                "notes.listed(calendarId, fetch.windowIds, whole, fetch.events.map { it.id } + fetch.failedGets.map { it.eventId }) " +
                "strikes.onTaken = { eventId -> notes.taken(calendarId, eventId) }"
        ))
        assertTrue(squash(code(adapter)).contains(".also { strikes -> noteListed(calInfo.id, fetch, strikes) }"))
        assertTrue(body("private fun noteUnchanged(").contains(
            "runNotes?.unchanged(calendarId, EventDownloadFailures.strikesOf(prefs, accountName, calendarId).keys, whole)"
        ))
        assertTrue(source("src/main/java/me/proton/sync/calendar/EventDownloadFailures.kt").contains("onTaken?.invoke(eventId)"))
        assertTrue(body("private fun noteUndecryptableEvent(").contains(
            "runBlocking { calendarEventSyncDao.setSyncTag(account.name, listOf(eventId), EventRetimePlanner.RETIME_TAG) } " +
                "runNotes?.gaveUp(calInfo.id, eventId) return"
        ))
        // Given up: a write or a request that failed at more syncs than fail for one event.
        val notWritten = body("private fun noteEventNotWritten(")
        assertTrue(notWritten, notWritten.substringBefore("return").contains("runNotes?.gaveUp(calInfo.id, event.id)"))
        assertTrue(body("private fun noteFailedEventGets(").contains("if (!it) runNotes?.gaveUp(calInfo.id, f.eventId)"))
    }

    @Test
    fun `this member's part goes up alone as an invitation's does, and the edit is settled with it`() {
        val own = body("private fun sendOwnPartAlone(")
        // For a row without a record the phone's part, as an ordinary update sends it; else what the phone changed, the rest
        // as Proton has it now.
        assertTrue(own, own.contains(
            "val push = if (mapping.personalBaseline == null) { " +
                "InviteePersonalPart.Push(parts.apiNotifications, parts.apiColor, remindersFromPhone = true, colorFromPhone = true) } " +
                "else InviteePersonalPart.plan( mapping.personalBaseline, parts.personalState, parts.apiNotifications, parts.apiColor, " +
                "protonKnown = true, event.notifications, event.color )"
        ))
        val sent = own.indexOf("val saved = runBlocking { pushPersonalPart(account, mapping.protonCalendarId, event.id, push.notifications, push.color) }")
        val recorded = own.indexOf("settleInviteePersonalPart(account, mapping, parts, push, saved, row.title, settled) if (!settled) return")
        val cleared = own.indexOf("clearSentEdit(provider, account, rowId, row.asRead)")
        assertTrue(own, sent >= 0 && recorded > sent && cleared > recorded)
        assertTrue(own, own.contains("val settled = saved || ownPartGivenUp(rowId, \"Update\")"))
        // Not saved, it stays for the next sync twice, by the count of the event's rejected uploads.
        val givenUp = body("private fun ownPartGivenUp(")
        assertTrue(givenUp, givenUp.contains("val key = \"upload_reject_count_\$rowId\" val attempt = prefs.getInt(key, 0) + 1 if (attempt < 3) {"))
        assertTrue(body("private fun handleUploadOpRejection(").contains(
            "if (personalOnly && !personalSaved && !ownPartGivenUp(androidEventId, phase)) { " +
                "synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ } return false }"
        ))
    }

    @Test
    fun `the notes live for one run, whose end asks for the sync Android dropped`() {
        val run = body("private fun doPerformSync(")
        val made = run.indexOf("val notes = CalendarRunNotes(syncStartedMs) runNotes = notes")
        val ran = run.indexOf("SyncUtils.runUninterruptible {")
        val gone = run.indexOf("runNotes = null")
        val saved = run.indexOf("SyncUtils.savePostSyncResult(")
        val asked = run.indexOf("if (err == null && !syncResult.hasError()) askForSyncOfEditDuringRun(account, provider, extras, notes)")
        assertTrue(run, made >= 0 && ran > made && gone > ran && saved > gone && asked > saved)
        val ask = body("private fun askForSyncOfEditDuringRun(")
        // First, and after any run: a change that waits for another sync's download (review finding R11FIX-REV-3).
        assertTrue(ask, ask.startsWith("account: Account, provider: ContentProviderClient, extras: Bundle, notes: CalendarRunNotes) { try { " +
            // An email whose sending is not known is asked about a few minutes later, whatever else this run left (2.2.11).
            "val unsure = UnsureEmailStore.read(PreferenceManager.getDefaultSharedPreferences(context), account.name) " +
            "if (UnsureEmails.askSoon(unsure, System.currentTimeMillis())) { SyncWorker.syncForEmailsIn(context, account.name, UnsureEmails.ASK_AGAIN_MINUTES, " +
            "manual = extras.getBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, false)) } " +
            "if (notes.downloadAwaited) return SyncScheduling.requestFollowUpSync(context, account, extras) " +
            "if (!SyncScheduling.isAndroidsUploadSync(extras)) return " +
            "val leaves = notes.leavesEdit(CalendarRunNotes.pendingRows(provider, account)) { rowId, read -> " +
            "eventNow(provider, rowId, read)?.let { read.changedSince(it, EventAsRead.Sends.EVENT, guestOwnAddresses(account.name)) }.orEmpty().isNotEmpty() } " +
            "if (!leaves) return SyncScheduling.requestSyncForEditDuringRun(context, account, SyncConstants.AUTHORITY_CALENDAR, account.name)"))
        assertTrue(body("private fun readAttendeesToSend(").contains("runNotes?.sending(androidEventId, row.asRead)"))
        // An ordinary request with the app's own rules, that differs from the running sync's; as Android's own, on Manual only too.
        val request = body("internal fun requestSyncForEditDuringRun(", source(SCHEDULING))
        assertTrue(request, request.contains("val extras = putRunningSyncId(Bundle(), account, authority)"))
        assertTrue(request, request.contains(
            "requestBackgroundSync( context, account, authority, parentAccountName, extras, manualOnlyApplies = false )"
        ))
        // The app's own request is never taken for Android's, so one run asks at most once and no chain comes of it.
        assertTrue(source(SCHEDULING).contains("extras.putBoolean(SyncConstants.EXTRA_APP_REQUEST, true)"))
        // The sync a waiting change asks for: both kinds carry the mark their run reads, so neither asks for another.
        assertTrue(request, request.contains("if (followUp) extras.putBoolean(SyncConstants.EXTRA_FOLLOW_UP, true)"))
        val more = body("internal fun requestFollowUpSync(", source(SCHEDULING))
        assertTrue(more, more.contains(
            "val how = followUpOf( manual = run.getBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, false), " +
                "followUp = run.getBoolean(SyncConstants.EXTRA_FOLLOW_UP, false), )"
        ))
        assertTrue(more, more.contains("if (how == FollowUp.ORDINARY) return requestSyncForEditDuringRun( context, account, SyncConstants.AUTHORITY_CALENDAR, account.name, followUp = true )"))
        // As the user's own, with the running sync's id, and never into a full re-sync's preparation.
        assertTrue(more, more.contains("val preparing = FullResyncHold.isPreparing(account.name, SyncConstants.AUTHORITY_CALENDAR)"))
        assertTrue(more, more.contains(
            "if (how == FollowUp.USERS && !preparing) { val extras = userSyncExtras(context, account.name, answering = account) " +
                "extras.putBoolean(SyncConstants.EXTRA_FOLLOW_UP, true) " +
                "ContentResolver.requestSync(account, SyncConstants.AUTHORITY_CALENDAR, extras) }"
        ))
    }

    @Test
    fun `where the phone keeps no writers the re-sync's settle compares this member's part and the guests too`() {
        val settle = body("private suspend fun settleResyncDownloads(")
        assertTrue(settle, settle.contains(
            "baselines[rowId] = m.sharedFingerprint.takeIf { read.mutatorsReadable || personalPartAsRecorded(provider, account, rowId, m) }"
        ))
        val part = body("private fun personalPartAsRecorded(")
        assertTrue(part, part.contains("if (mapping.cachedIsOrganizer == 0) return false"))
        assertTrue(part, part.contains(
            "if (PersonalBaseline.remindersEdited(mapping.personalBaseline, personal) || PersonalBaseline.colorEdited(mapping.personalBaseline, personal)) { return false }"
        ))
        assertTrue(part, part.contains(
            "return mapping.guestFingerprint == null || mapping.guestFingerprint == guestBaselineOf(provider, account.name, rowId)"
        ))
    }
}
