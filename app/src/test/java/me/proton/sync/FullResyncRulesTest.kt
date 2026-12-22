package me.proton.sync

import me.proton.sync.FullResyncRules.DownloadedRow
import me.proton.sync.FullResyncRules.UploadRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The full re-sync's rules entry by entry (FullResyncRules, B-092, 2.2.10): which events go up as the re-sync's under a
 * Local to Remote record, which downloaded events and contacts a Remote to Local record settles, and when a retry still
 * counts as the re-sync's. The tables of the approved B-092 design (its Tests section).
 */
class FullResyncRulesTest {

    private val t0 = 1_800_000_000_000L
    private val l2r = FullResyncRecord.Record(SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE, "aaaaaaaaaaaaaaaa", t0, t0, t0 + FullResyncRecord.LIFETIME_MS)
    private val r2l = l2r.copy(direction = SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL)
    private val fp = "0123456789abcdef"
    private val stamp = FullResyncRecord.stamp(l2r.id, fp)
    private val own = "me.proton.sync"

    // ---- Local to Remote ----

    @Test
    fun `a row still as stamped under the open record goes up as the re-sync's`() {
        assertTrue(FullResyncRules.uploadsAsResync(l2r, stamp, fp))
    }

    @Test
    fun `every other row goes up as in any sync`() {
        assertFalse("created after the press: no stamp", FullResyncRules.uploadsAsResync(l2r, null, fp))
        assertFalse("edited or deleted after the press", FullResyncRules.uploadsAsResync(l2r, stamp, "fedcba9876543210"))
        assertFalse("stamped by an older record", FullResyncRules.uploadsAsResync(l2r, FullResyncRecord.stamp("bbbbbbbbbbbbbbbb", fp), fp))
        assertFalse("the record has ended or expired", FullResyncRules.uploadsAsResync(null, stamp, fp))
        assertFalse("a Remote to Local record stamps nothing", FullResyncRules.uploadsAsResync(r2l, stamp, fp))
        assertFalse("an unreadable row is a change", FullResyncRules.uploadsAsResync(l2r, stamp, null))
        assertFalse("a stamp another writer left", FullResyncRules.uploadsAsResync(l2r, "something else", fp))
    }

    @Test
    fun `a series goes up as the re-sync's only when its cancelled occurrences all do`() {
        val series = UploadRow(1, null, cancelled = false, deleted = false, asResync = true)
        val prepared = UploadRow(2, 1, cancelled = true, deleted = false, asResync = true)
        val cancelledLater = UploadRow(3, 1, cancelled = true, deleted = false, asResync = false)
        assertEquals(setOf(1L, 2L), FullResyncRules.resyncUploads(listOf(series, prepared)))
        // An occurrence cancelled after the press: the series and the prepared occurrence carry its EXDATE too, so none
        // of them may go up without the update email, whichever runs first.
        assertEquals(emptySet<Long>(), FullResyncRules.resyncUploads(listOf(series, prepared, cancelledLater)))
        // The series edited after the press: its cancelled occurrences go up with it.
        assertEquals(emptySet<Long>(), FullResyncRules.resyncUploads(listOf(series.copy(asResync = false), prepared)))
        // Without its series in this upload the occurrences still go up together.
        assertEquals(emptySet<Long>(), FullResyncRules.resyncUploads(listOf(prepared, cancelledLater)))
        assertEquals(setOf(2L), FullResyncRules.resyncUploads(listOf(prepared)))
    }

    @Test
    fun `a changed occurrence and a deletion go up on their own`() {
        val series = UploadRow(1, null, cancelled = false, deleted = false, asResync = true)
        val changedOccurrence = UploadRow(4, 1, cancelled = false, deleted = false, asResync = false)
        val deletedOccurrence = UploadRow(5, 1, cancelled = false, deleted = true, asResync = false)
        val otherSeries = UploadRow(6, null, cancelled = false, deleted = false, asResync = true)
        val deletedPrepared = UploadRow(7, null, cancelled = false, deleted = true, asResync = true)
        assertEquals(
            setOf(1L, 6L, 7L),
            FullResyncRules.resyncUploads(listOf(series, changedOccurrence, deletedOccurrence, otherSeries, deletedPrepared))
        )
        // A tombstone of the series itself is its own deletion: its cancelled occurrences are judged on their own.
        val seriesDeletedLater = UploadRow(1, null, cancelled = false, deleted = true, asResync = false)
        val prepared = UploadRow(2, 1, cancelled = true, deleted = false, asResync = true)
        assertEquals(setOf(2L), FullResyncRules.resyncUploads(listOf(seriesDeletedLater, prepared)))
    }

    @Test
    fun `the series a row goes up with`() {
        assertEquals("a series or a single event is its own", 1L, FullResyncRules.seriesOf(1, null, cancelled = false, deleted = false))
        assertEquals("a cancelled occurrence goes up with its series", 1L, FullResyncRules.seriesOf(2, 1, cancelled = true, deleted = false))
        assertEquals("a changed occurrence goes up on its own", null, FullResyncRules.seriesOf(4, 1, cancelled = false, deleted = false))
        assertEquals("a deletion goes up on its own", null, FullResyncRules.seriesOf(1, null, cancelled = false, deleted = true))
        assertEquals(null, FullResyncRules.seriesOf(2, 1, cancelled = true, deleted = true))
    }

    // ---- Local to Remote, right before each row goes up (B-092 review F1) ----

    private val other = "fedcba9876543210"
    private fun now(id: Long, s: String? = stamp, f: String? = fp) = FullResyncRules.RowNow(id, s, f)

    @Test
    fun `a row still as prepared when its turn comes goes up as the re-sync's`() {
        assertTrue(FullResyncRules.stillResync(l2r, decided = true, rowId = 1, now = listOf(now(1))))
        // A series with its prepared cancelled occurrences, all still as stamped.
        assertTrue(FullResyncRules.stillResync(l2r, true, 1, listOf(now(1), now(2), now(3))))
    }

    @Test
    fun `a row changed after the upload began goes up as in any sync`() {
        assertFalse("edited after the start decided", FullResyncRules.stillResync(l2r, true, 1, listOf(now(1, f = other))))
        assertFalse("its series edited meanwhile", FullResyncRules.stillResync(l2r, true, 2, listOf(now(1, f = other), now(2))))
        assertFalse("an occurrence cancelled meanwhile: a new row without a stamp", FullResyncRules.stillResync(l2r, true, 1, listOf(now(1), now(9, s = null))))
        assertFalse("deleted meanwhile, or unreadable now", FullResyncRules.stillResync(l2r, true, 1, listOf(now(1, f = null))))
        assertFalse("gone meanwhile", FullResyncRules.stillResync(l2r, true, 1, emptyList()))
        assertFalse("gone, while its series is still there", FullResyncRules.stillResync(l2r, true, 2, listOf(now(1))))
        assertFalse("the start already made it ordinary", FullResyncRules.stillResync(l2r, false, 1, listOf(now(1))))
        assertFalse("a Remote to Local record", FullResyncRules.stillResync(r2l, true, 1, listOf(now(1))))
        assertFalse("the record ended", FullResyncRules.stillResync(null, true, 1, listOf(now(1))))
        assertFalse("stamped by an older record", FullResyncRules.stillResync(l2r, true, 1, listOf(now(1, s = FullResyncRecord.stamp("bbbbbbbbbbbbbbbb", fp)))))
    }

    @Test
    fun `after a clean run, the rows still as prepared that the upload took keep the record, and only those`() {
        // Review finding R2-RECORD-END of the round-2 merge: a prepared row Proton keeps refusing is still dirty after a
        // run that counts as clean; ended there, the record let it go up later as an ordinary edit, with its emails.
        val all = (1L..8L).toSet()
        assertEquals(0, FullResyncRules.preparedLeft(l2r, emptyList(), all))
        assertEquals("refused, still as prepared", 2, FullResyncRules.preparedLeft(l2r, listOf(now(1), now(2)), all))
        assertEquals(
            "one still as prepared; a row changed, created, unreadable or another record's goes up as in any sync anyway",
            1,
            FullResyncRules.preparedLeft(
                l2r,
                listOf(
                    now(3),
                    now(4, f = other),
                    now(5, s = null),
                    now(6, f = null),
                    now(7, s = FullResyncRecord.stamp("bbbbbbbbbbbbbbbb", fp)),
                    now(8, s = "something else"),
                ),
                all
            )
        )
        assertEquals("a Remote to Local record stamps nothing", 0, FullResyncRules.preparedLeft(r2l, listOf(now(1), now(2)), all))
        assertEquals("nor does it with no run behind it", 0, FullResyncRules.preparedLeft(r2l, listOf(now(1), now(2)), null))
    }

    @Test
    fun `a row held back for the user's answer keeps nothing, so a kept new event never holds the record open`() {
        // Review finding RV-1 of the round-2 merge: a new event held in a shared calendar (waiting or kept), a collision, an
        // event Proton deleted that the deletion rules keep: still dirty and as stamped, they are not rows the upload took
        // (FullResyncCalendar.uploadTook). Counted, a kept one held every Local to Remote record of its account open for the
        // seven days, and a waiting one until the user answered, after which it went up as the re-sync's: no invitation.
        val refused = now(1)
        val waiting = now(2)
        val kept = now(3)
        val collision = now(4)
        assertEquals("only the refused row the upload took", 1, FullResyncRules.preparedLeft(l2r, listOf(refused, waiting, kept, collision), setOf(1L)))
        assertEquals("a clean run whose upload took nothing ends the record", 0, FullResyncRules.preparedLeft(l2r, listOf(waiting, kept), emptySet()))
        // A run whose upload read no rows says nothing about them: every row still as prepared counts, so the record stays
        // while one is left, and ends when none is.
        assertEquals(2, FullResyncRules.preparedLeft(l2r, listOf(waiting, kept), null))
        assertEquals(0, FullResyncRules.preparedLeft(l2r, listOf(now(5, f = other)), null))
    }

    @Test
    fun `a held new event whose stamps an answer took off goes up as any new event, with its invitations`() {
        // Review finding RV-1: Move rewrites CALENDAR_ID and ORGANIZER only, which the fingerprint does not cover, so a moved
        // or published row was still as stamped and went up as the re-sync's, with no emails. Its stamp taken off
        // (NewEventHoldActions, ResyncFingerprint.unstampOps), it is a row with no stamp: ordinary at the start of the upload
        // and right before it goes up, whatever record is open.
        assertFalse(FullResyncRules.uploadsAsResync(l2r, null, fp))
        assertEquals(emptySet<Long>(), FullResyncRules.resyncUploads(listOf(UploadRow(9, null, cancelled = false, deleted = false, asResync = false))))
        assertFalse(FullResyncRules.stillResync(l2r, true, 9, listOf(now(9, s = null))))
        // Nor does it keep the record, whether the upload took it or not.
        assertEquals(0, FullResyncRules.preparedLeft(l2r, listOf(now(9, s = null)), setOf(9L)))
        assertEquals(0, FullResyncRules.preparedLeft(l2r, listOf(now(9, s = null)), null))
    }

    @Test
    fun `Keep mine's rows with their stamps taken off go up as in any sync, a series with its cancelled occurrences`() {
        // Round 9: "Keep mine" on a collision prompt takes the open record's stamps off the event's rows still as stamped
        // (EventConflictReceiver, FullResyncCalendar.keepMineRows): the row itself, and for a series its own row and its
        // pending cancelled occurrences, whose one update carries the EXDATE set.
        val series = UploadRow(1, null, cancelled = false, deleted = false, asResync = false)
        val occurrence = UploadRow(2, 1, cancelled = true, deleted = false, asResync = false)
        assertEquals(emptySet<Long>(), FullResyncRules.resyncUploads(listOf(series, occurrence)))
        // The series' own row unstamped is enough to make every row of its update ordinary, whichever runs first.
        assertEquals(emptySet<Long>(), FullResyncRules.resyncUploads(listOf(series, occurrence.copy(asResync = true))))
        assertFalse(FullResyncRules.stillResync(l2r, true, 2, listOf(now(1, s = null), now(2))))
        assertFalse(FullResyncRules.stillResync(l2r, true, 1, listOf(now(1, s = null), now(2, s = null))))
        // A single edit's own update, the same.
        assertFalse(FullResyncRules.stillResync(l2r, true, 4, listOf(now(4, s = null))))
        // A deleted single edit of the series keeps its stamp: its deletion goes up on its own, as the re-sync's.
        val deletedEdit = UploadRow(5, 1, cancelled = false, deleted = true, asResync = true)
        assertEquals(setOf(5L), FullResyncRules.resyncUploads(listOf(series, occurrence, deletedEdit)))
        // And a row released so keeps no record open.
        assertEquals(0, FullResyncRules.preparedLeft(l2r, listOf(now(1, s = null), now(2, s = null)), setOf(1L, 2L)))
    }

    // ---- Remote to Local, calendar ----

    private fun row(
        mutators: String? = null,
        mapped: Boolean = true,
        baseline: String? = "base",
        current: String? = "base",
        deleted: Boolean = false,
        protonId: Boolean = true,
        id: Long = 10,
    ) = DownloadedRow(id, deleted, protonId, mutators, mapped, baseline, current)

    @Test
    fun `a downloaded row the provider marked, unchanged since, is settled`() {
        assertTrue(FullResyncRules.settlesDownloadedEvent(row(), own, mutatorsReadable = true, dirtyAtStart = null))
        assertTrue(FullResyncRules.settlesDownloadedEvent(row(mutators = ""), own, true, null))
        assertTrue("this app's own writes", FullResyncRules.settlesDownloadedEvent(row(mutators = own), own, true, null))
        assertTrue(FullResyncRules.settlesDownloadedEvent(row(mutators = "$own, $own"), own, true, null))
        assertTrue("an unmapped download placeholder", FullResyncRules.settlesDownloadedEvent(row(mapped = false, baseline = null, current = "x"), own, true, null))
        // Dirty before the run started too: settled by state, as one a run that died before its settle left.
        assertTrue(FullResyncRules.settlesDownloadedEvent(row(), own, true, dirtyAtStart = setOf(10)))
    }

    @Test
    fun `a downloaded row the user changed since is kept`() {
        assertFalse("another app wrote it", FullResyncRules.settlesDownloadedEvent(row(mutators = "com.example.calendar"), own, true, null))
        assertFalse(FullResyncRules.settlesDownloadedEvent(row(mutators = "$own,com.example.calendar"), own, true, null))
        assertFalse("its shared fields changed", FullResyncRules.settlesDownloadedEvent(row(current = "changed"), own, true, null))
        assertFalse("no baseline to compare", FullResyncRules.settlesDownloadedEvent(row(baseline = null), own, true, null))
        assertFalse("unreadable now", FullResyncRules.settlesDownloadedEvent(row(current = null), own, true, null))
        assertFalse("a deletion made on the phone", FullResyncRules.settlesDownloadedEvent(row(deleted = true), own, true, null))
        assertFalse("made on the phone", FullResyncRules.settlesDownloadedEvent(row(protonId = false, mapped = false), own, true, null))
    }

    @Test
    fun `without MUTATORS only rows marked during the run are settled`() {
        assertTrue(FullResyncRules.settlesDownloadedEvent(row(), own, mutatorsReadable = false, dirtyAtStart = setOf(99)))
        assertFalse("dirty before the run", FullResyncRules.settlesDownloadedEvent(row(), own, false, setOf(10)))
        assertFalse("the start not known", FullResyncRules.settlesDownloadedEvent(row(), own, false, null))
        assertFalse("shared fields changed", FullResyncRules.settlesDownloadedEvent(row(current = "changed"), own, false, emptySet()))
    }

    // ---- Remote to Local, contacts ----

    @Test
    fun `only contacts this run wrote and that were clean at its start are settled`() {
        val dirtyNow = listOf(1L, 2L, 3L, 4L)
        // 1: downloaded and marked by the phone. 2: created on the phone during the run (not written by the download).
        // 3: written by an earlier run and edited since (dirty at the start). 4: made on the phone, never downloaded.
        assertEquals(listOf(1L), FullResyncRules.settledContacts(dirtyNow, written = setOf(1L, 3L, 5L), dirtyAtStart = setOf(3L, 4L)))
        assertEquals(emptyList<Long>(), FullResyncRules.settledContacts(dirtyNow, emptySet(), emptySet()))
    }

    // ---- Retries ----

    @Test
    fun `a forced run counts as the re-sync's only while its record is open`() {
        assertTrue(FullResyncRules.countsAsForced(forceFlag = true, recordOpen = true))
        assertFalse(FullResyncRules.countsAsForced(forceFlag = true, recordOpen = false))
        assertFalse(FullResyncRules.countsAsForced(forceFlag = false, recordOpen = true))
    }
}
