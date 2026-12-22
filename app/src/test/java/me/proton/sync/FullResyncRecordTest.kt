package me.proton.sync

import me.proton.sync.backup.BackupSettings
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The full re-sync's stored record (FullResyncRecord, B-092, 2.2.10): how it is written, read, replaced, ended and
 * expired, and that it stays with its account and never leaves the phone. Made-up account names only.
 */
class FullResyncRecordTest {

    private val account = "someone@example.test"
    private val calendar = FullResyncRecord.TYPE_CALENDAR
    private val contacts = FullResyncRecord.TYPE_CONTACTS
    private val r2l = SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL
    private val l2r = SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE
    private val t0 = 1_800_000_000_000L
    private val hour = 60 * 60 * 1000L

    @Test
    fun `a record survives its encoding`() {
        val r = FullResyncRecord.Record(r2l, "0123456789abcdef", t0, t0 + 5, t0 + FullResyncRecord.LIFETIME_MS, setOf("12:d", "13:0a1b2c3d"))
        assertEquals(r, FullResyncRecord.decode(FullResyncRecord.encode(r)))
        val notReady = r.copy(direction = l2r, readyAt = null, groups = emptySet())
        assertEquals(notReady, FullResyncRecord.decode(FullResyncRecord.encode(notReady)))
        assertTrue(r.remoteToLocal)
        assertFalse(r.localToRemote)
        assertEquals("Remote to Local", r.directionLabel)
        assertEquals("Local to Remote", notReady.directionLabel)
    }

    @Test
    fun `anything this version did not write reads as no record`() {
        val good = FullResyncRecord.encode(FullResyncRecord.Record(r2l, "0123456789abcdef", t0, null, t0 + 10, emptySet()))
        assertNotNull(FullResyncRecord.decode(good))
        for (bad in listOf(
            null, "", "garbage", good.replaceFirst("1|", "2|"), good.replace("remote_to_local", "sideways"),
            good.replace("0123456789abcdef", "0123456789ABCDEF"), good.replace("0123456789abcdef", "short"),
            "1|remote_to_local|0123456789abcdef|x|||", "1|remote_to_local|0123456789abcdef|$t0||${t0 - 1}|",
            "$good|extra", "1|remote_to_local|0123456789abcdef|$t0||${t0 + 10}|12:title", "1|remote_to_local|0123456789abcdef|$t0|x|${t0 + 10}|",
        )) {
            assertNull(bad, FullResyncRecord.decode(bad))
        }
    }

    @Test
    fun `a malformed stored value is ignored and removed when read`() {
        val prefs = FakePrefs()
        prefs.values[SyncPreferences.fullResyncKey(calendar, account)] = "1|nonsense"
        assertEquals(FullResyncRecord.Lookup(null), FullResyncRecord.lookup(prefs, account, calendar, t0))
        assertFalse(prefs.values.containsKey(SyncPreferences.fullResyncKey(calendar, account)))
    }

    @Test
    fun `opening a record is committed, and replaces the older one of the same account and type only`() {
        val prefs = FakePrefs()
        val first = FullResyncRecord.open(prefs, account, calendar, r2l, t0, id = "aaaaaaaaaaaaaaaa")
        assertNull(first.replaced)
        assertEquals(1, prefs.commits)
        assertNull(first.record.readyAt)
        assertEquals(t0 + FullResyncRecord.LIFETIME_MS, first.record.expiresAt)
        val other = FullResyncRecord.open(prefs, account, contacts, r2l, t0, id = "cccccccccccccccc")
        assertNull("another type is another record", other.replaced)
        val second = FullResyncRecord.open(prefs, account, calendar, l2r, t0 + 1, id = "bbbbbbbbbbbbbbbb")
        assertEquals(first.record, second.replaced)
        assertEquals(second.record, FullResyncRecord.lookup(prefs, account, calendar, t0 + 2).record)
        assertEquals(other.record, FullResyncRecord.lookup(prefs, account, contacts, t0 + 2).record)
        assertNull("another account has none", FullResyncRecord.lookup(prefs, "other@example.test", calendar, t0 + 2).record)
    }

    @Test
    fun `a record that cannot be stored puts the old value back and stops the preparation`() {
        val prefs = FakePrefs()
        val old = FullResyncRecord.open(prefs, account, calendar, r2l, t0, id = "aaaaaaaaaaaaaaaa").record
        prefs.commitResult = false
        try {
            FullResyncRecord.open(prefs, account, calendar, l2r, t0 + 1, id = "bbbbbbbbbbbbbbbb")
            throw AssertionError("expected the open to fail")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("could not be stored"))
        }
        prefs.commitResult = true
        assertEquals(old, FullResyncRecord.lookup(prefs, account, calendar, t0 + 2).record)
        val fresh = FakePrefs().apply { commitResult = false }
        try {
            FullResyncRecord.open(fresh, account, contacts, r2l, t0)
            throw AssertionError("expected the open to fail")
        } catch (e: IllegalStateException) {
            assertTrue(fresh.values.isEmpty())
        }
    }

    @Test
    fun `ready is stamped on the same record only`() {
        val prefs = FakePrefs()
        val r = FullResyncRecord.open(prefs, account, calendar, r2l, t0, id = "aaaaaaaaaaaaaaaa").record
        assertFalse(FullResyncRecord.markReady(prefs, account, calendar, "bbbbbbbbbbbbbbbb", t0 + 5))
        assertNull(FullResyncRecord.peek(prefs, account, calendar)!!.readyAt)
        assertTrue(FullResyncRecord.markReady(prefs, account, calendar, r.id, t0 + 5))
        assertEquals(t0 + 5, FullResyncRecord.peek(prefs, account, calendar)!!.readyAt)
        assertFalse("none stored", FullResyncRecord.markReady(prefs, account, contacts, r.id, t0 + 5))
    }

    @Test
    fun `a read after the expiry returns nothing, removes it and says so`() {
        val prefs = FakePrefs()
        val r = FullResyncRecord.open(prefs, account, calendar, l2r, t0, id = "aaaaaaaaaaaaaaaa").record
        assertEquals(r, FullResyncRecord.lookup(prefs, account, calendar, r.expiresAt - 1).record)
        val late = FullResyncRecord.lookup(prefs, account, calendar, r.expiresAt)
        assertNull(late.record)
        assertEquals(r, late.expired)
        assertNull(FullResyncRecord.peek(prefs, account, calendar))
        assertEquals(FullResyncRecord.Lookup(null), FullResyncRecord.lookup(prefs, account, calendar, r.expiresAt))
    }

    @Test
    fun `a clock set back never stretches a record more than a day past its lifetime`() {
        val r = FullResyncRecord.Record(r2l, "aaaaaaaaaaaaaaaa", t0, t0, t0 + FullResyncRecord.LIFETIME_MS)
        assertTrue(FullResyncRecord.live(r, t0 + 1))
        assertTrue(FullResyncRecord.live(r, t0 + FullResyncRecord.LIFETIME_MS - 1))
        assertFalse(FullResyncRecord.live(r, t0 + FullResyncRecord.LIFETIME_MS))
        assertTrue("the expiry is exactly a lifetime away", FullResyncRecord.live(r, t0))
        assertEquals(24 * hour, FullResyncRecord.CLOCK_SLACK_MS)
        // Set back further than a day: it ends, so it never applies for longer than its lifetime and that day.
        assertFalse("the clock went back a day and a millisecond", FullResyncRecord.live(r, t0 - FullResyncRecord.CLOCK_SLACK_MS - 1))
        assertFalse("the clock went back 30 days", FullResyncRecord.live(r, t0 - 30 * 24 * hour))
    }

    @Test
    fun `a clock an automatic time correction sets back a little keeps the record`() {
        // Finding F3 of the B-092 review: a clock that ran fast, corrected back right after the press, read the record as
        // expired at its first sync and removed it, which dropped the whole protection.
        val prefs = FakePrefs()
        val r = FullResyncRecord.open(prefs, account, calendar, r2l, t0, id = "aaaaaaaaaaaaaaaa").record
        FullResyncRecord.markReady(prefs, account, calendar, r.id, t0 + 5)
        assertTrue("a millisecond", FullResyncRecord.live(r, t0 - 1))
        assertTrue("20 seconds", FullResyncRecord.live(r, t0 - 20_000))
        assertTrue("a minute", FullResyncRecord.live(r, t0 - 60_000))
        assertTrue("a day", FullResyncRecord.live(r, t0 - FullResyncRecord.CLOCK_SLACK_MS))
        val read = FullResyncRecord.lookup(prefs, account, calendar, t0 - 20_000)
        assertEquals(r.copy(readyAt = t0 + 5), read.record)
        assertNull(read.expired)
        // A run that starts before the ready time on the clock never ends it; the next one after it does.
        assertNull(FullResyncRecord.endAfterCleanRun(prefs, account, calendar, r.id, t0 - 20_000))
        assertNotNull(FullResyncRecord.endAfterCleanRun(prefs, account, calendar, r.id, t0 + 10))
        // Set back more than a day: removed when read, and the log says why (FullResyncRuns.expiredWhy).
        val far = FullResyncRecord.open(prefs, account, calendar, r2l, t0, id = "bbbbbbbbbbbbbbbb").record
        val gone = FullResyncRecord.lookup(prefs, account, calendar, t0 - 2 * 24 * hour)
        assertNull(gone.record)
        assertEquals(far, gone.expired)
        assertEquals(
            "ended: the phone's clock was set back, it now reads 2880 min before the preparation",
            FullResyncRuns.expiredWhy(far, t0 - 2 * 24 * hour)
        )
        assertEquals("expired 1 min ago", FullResyncRuns.expiredWhy(far, far.expiresAt + 60_000))
    }

    @Test
    fun `a clean run ends only the record it started under, once that was ready before it started`() {
        val prefs = FakePrefs()
        val r = FullResyncRecord.open(prefs, account, calendar, r2l, t0, id = "aaaaaaaaaaaaaaaa").record
        // Not ready: a run never ends a record whose preparation is still running (or was lost half way).
        assertNull(FullResyncRecord.endAfterCleanRun(prefs, account, calendar, r.id, t0 + 10))
        FullResyncRecord.markReady(prefs, account, calendar, r.id, t0 + 5)
        // A run that started before the preparation finished may apply it, but never ends it.
        assertNull(FullResyncRecord.endAfterCleanRun(prefs, account, calendar, r.id, t0 + 4))
        // A run that saw no record at its start, or another one, ends nothing.
        assertNull(FullResyncRecord.endAfterCleanRun(prefs, account, calendar, null, t0 + 10))
        assertNull(FullResyncRecord.endAfterCleanRun(prefs, account, calendar, "bbbbbbbbbbbbbbbb", t0 + 10))
        assertNull(FullResyncRecord.endAfterCleanRun(prefs, account, contacts, r.id, t0 + 10))
        assertNotNull(FullResyncRecord.peek(prefs, account, calendar))
        assertEquals(
            FullResyncRecord.AfterRun(r.copy(readyAt = t0 + 5), ended = true),
            FullResyncRecord.endAfterCleanRun(prefs, account, calendar, r.id, t0 + 5)
        )
        assertNull(FullResyncRecord.peek(prefs, account, calendar))
    }

    @Test
    fun `a Local to Remote record stays while a row it prepared still waits to go up`() {
        // Review finding R2-RECORD-END of the round-2 merge: an upload Proton keeps refusing fails only its first three runs,
        // an operation rejected inside a 200 fails none, so a clean run ended the record while a prepared row was still
        // dirty, and the row went up later as an ordinary edit, emailing its guests about the re-sync.
        val prefs = FakePrefs()
        val r = FullResyncRecord.open(prefs, account, calendar, l2r, t0, id = "aaaaaaaaaaaaaaaa").record
        FullResyncRecord.markReady(prefs, account, calendar, r.id, t0 + 5)
        val ready = r.copy(readyAt = t0 + 5)
        val asked = ArrayList<FullResyncRecord.Record>()
        // Two rows left: kept, and asked about the stored record.
        assertEquals(
            FullResyncRecord.AfterRun(ready, ended = false, left = 2),
            FullResyncRecord.endAfterCleanRun(prefs, account, calendar, r.id, t0 + 10) { asked += it; 2 }
        )
        assertEquals(listOf(ready), asked)
        assertEquals(ready, FullResyncRecord.peek(prefs, account, calendar))
        // Rows that cannot be read keep it too: never ended on an unreadable provider.
        assertEquals(
            FullResyncRecord.AfterRun(ready, ended = false, left = null),
            FullResyncRecord.endAfterCleanRun(prefs, account, calendar, r.id, t0 + 10) { null }
        )
        assertEquals(ready, FullResyncRecord.peek(prefs, account, calendar))
        // None left: the clean run ends it.
        assertEquals(
            FullResyncRecord.AfterRun(ready, ended = true),
            FullResyncRecord.endAfterCleanRun(prefs, account, calendar, r.id, t0 + 10) { 0 }
        )
        assertNull(FullResyncRecord.peek(prefs, account, calendar))
        // A record the run may not end is never asked about: no read of the phone for nothing.
        val other = FullResyncRecord.open(prefs, account, calendar, l2r, t0, id = "bbbbbbbbbbbbbbbb").record
        assertNull(FullResyncRecord.endAfterCleanRun(prefs, account, calendar, other.id, t0 + 10) { throw AssertionError("not ready: no read") })
        FullResyncRecord.markReady(prefs, account, calendar, other.id, t0 + 20)
        assertNull(FullResyncRecord.endAfterCleanRun(prefs, account, calendar, other.id, t0 + 10) { throw AssertionError("started before ready: no read") })
        assertNull(FullResyncRecord.endAfterCleanRun(prefs, account, calendar, r.id, t0 + 30) { throw AssertionError("another record: no read") })
        assertEquals("bbbbbbbbbbbbbbbb", FullResyncRecord.peek(prefs, account, calendar)!!.id)
    }

    @Test
    fun `a Remote to Local record ends at a clean run without reading the rows`() {
        val prefs = FakePrefs()
        val r = FullResyncRecord.open(prefs, account, calendar, r2l, t0, id = "aaaaaaaaaaaaaaaa").record
        FullResyncRecord.markReady(prefs, account, calendar, r.id, t0 + 5)
        assertEquals(
            FullResyncRecord.AfterRun(r.copy(readyAt = t0 + 5), ended = true),
            FullResyncRecord.endAfterCleanRun(prefs, account, calendar, r.id, t0 + 10) { throw AssertionError("Remote to Local stamps no rows") }
        )
        // The contacts' Local to Remote record has no stamps: its sync passes no count, and a clean run ends it.
        val c = FullResyncRecord.open(prefs, account, contacts, l2r, t0, id = "cccccccccccccccc").record
        FullResyncRecord.markReady(prefs, account, contacts, c.id, t0 + 5)
        assertEquals(true, FullResyncRecord.endAfterCleanRun(prefs, account, contacts, c.id, t0 + 10)?.ended)
        assertNull(FullResyncRecord.peek(prefs, account, contacts))
    }

    @Test
    fun `a record replaced while its rows were read is not ended`() {
        val prefs = FakePrefs()
        val r = FullResyncRecord.open(prefs, account, calendar, l2r, t0, id = "aaaaaaaaaaaaaaaa").record
        FullResyncRecord.markReady(prefs, account, calendar, r.id, t0 + 5)
        // A new re-sync pressed while the count read the phone: its record stays, whatever the old one's rows say.
        val after = FullResyncRecord.endAfterCleanRun(prefs, account, calendar, r.id, t0 + 10) {
            FullResyncRecord.open(prefs, account, calendar, r2l, t0 + 7, id = "bbbbbbbbbbbbbbbb")
            0
        }
        assertNull(after)
        assertEquals("bbbbbbbbbbbbbbbb", FullResyncRecord.peek(prefs, account, calendar)!!.id)
    }

    @Test
    fun `a run under an older record never ends the newer one that replaced it`() {
        val prefs = FakePrefs()
        val older = FullResyncRecord.open(prefs, account, calendar, r2l, t0, id = "aaaaaaaaaaaaaaaa").record
        FullResyncRecord.markReady(prefs, account, calendar, older.id, t0 + 1)
        val newer = FullResyncRecord.open(prefs, account, calendar, l2r, t0 + 20, id = "bbbbbbbbbbbbbbbb").record
        FullResyncRecord.markReady(prefs, account, calendar, newer.id, t0 + 21)
        assertNull(FullResyncRecord.endAfterCleanRun(prefs, account, calendar, older.id, t0 + 30))
        assertEquals(newer.id, FullResyncRecord.peek(prefs, account, calendar)!!.id)
    }

    @Test
    fun `a failed preparation discards only its own record`() {
        val prefs = FakePrefs()
        val r = FullResyncRecord.open(prefs, account, contacts, r2l, t0, id = "aaaaaaaaaaaaaaaa").record
        assertFalse(FullResyncRecord.discard(prefs, account, contacts, "bbbbbbbbbbbbbbbb"))
        assertNotNull(FullResyncRecord.peek(prefs, account, contacts))
        assertTrue(FullResyncRecord.discard(prefs, account, contacts, r.id))
        assertNull(FullResyncRecord.peek(prefs, account, contacts))
        assertFalse(FullResyncRecord.discard(prefs, account, contacts, r.id))
    }

    @Test
    fun `the debug fixtures age and clear a record`() {
        val prefs = FakePrefs()
        val r = FullResyncRecord.open(prefs, account, calendar, l2r, t0, id = "aaaaaaaaaaaaaaaa").record
        FullResyncRecord.markReady(prefs, account, calendar, r.id, t0 + 1)
        val aged = FullResyncRecord.age(prefs, account, calendar, 170)!!
        assertEquals(t0 - 170 * hour, aged.createdAt)
        assertEquals(t0 + 1 - 170 * hour, aged.readyAt)
        assertEquals(r.expiresAt - 170 * hour, aged.expiresAt)
        assertFalse("170 hours is past the seven days", FullResyncRecord.live(aged, t0 + 2))
        assertEquals(aged, FullResyncRecord.lookup(prefs, account, calendar, t0 + 2).expired)
        assertNull(FullResyncRecord.age(prefs, account, calendar, 1))
        FullResyncRecord.open(prefs, account, calendar, r2l, t0, id = "bbbbbbbbbbbbbbbb")
        assertEquals("bbbbbbbbbbbbbbbb", FullResyncRecord.clear(prefs, account, calendar)!!.id)
        assertNull(FullResyncRecord.clear(prefs, account, calendar))
    }

    @Test
    fun `a preparation covers its section's types, and a failed one keeps only the records of types it changed`() {
        assertEquals(listOf(contacts, calendar), FullResyncPreparation.typesOf("all"))
        assertEquals(listOf(contacts), FullResyncPreparation.typesOf("contacts"))
        assertEquals(listOf(calendar), FullResyncPreparation.typesOf("calendar"))
        assertEquals(emptyList<String>(), FullResyncPreparation.typesOf("nothing"))
        val p = FullResyncPreparation.Prepared(account, l2r)
        assertEquals("nothing changed: no rules left behind", FullResyncPreparation.OnFailure.DISCARD, FullResyncPreparation.onFailure(p, calendar))
        p.changing(calendar)
        assertEquals("rows changed: kept, ready for the run that finishes them", FullResyncPreparation.OnFailure.READY, FullResyncPreparation.onFailure(p, calendar))
        p.changing(contacts)
        p.ready += contacts
        assertEquals("already ready: its time stays", FullResyncPreparation.OnFailure.LEAVE, FullResyncPreparation.onFailure(p, contacts))
    }

    @Test
    fun `new ids are random hex`() {
        val a = FullResyncRecord.newId()
        val b = FullResyncRecord.newId()
        assertTrue(a, Regex("[0-9a-f]{16}").matches(a))
        assertNotEquals(a, b)
    }

    @Test
    fun `a stamp names its record and the fingerprint, and nothing else reads as one`() {
        val stamp = FullResyncRecord.stamp("0123456789abcdef", "fedcba9876543210")
        assertEquals("0123456789abcdef:fedcba9876543210", stamp)
        assertEquals("0123456789abcdef" to "fedcba9876543210", FullResyncRecord.stampOf(stamp))
        for (bad in listOf(null, "", "x", "0123456789abcdef", "0123456789abcdef:", ":fedcba9876543210", "$stamp:extra",
            "0123456789ABCDEF:fedcba9876543210", "0123456789abcdef:fedcba987654321", "Google's own data")) {
            assertNull(bad, FullResyncRecord.stampOf(bad))
        }
    }

    @Test
    fun `the record goes with its account and moves with a rename, and is never exported`() {
        val keys = listOf(SyncPreferences.fullResyncKey(contacts, account), SyncPreferences.fullResyncKey(calendar, account))
        assertEquals(listOf("full_resync_contacts_$account", "full_resync_calendar_$account"), keys)
        for (key in keys) {
            assertEquals(listOf(account), SyncPreferences.accountNamesOfKey(key))
            assertFalse(key, BackupSettings.isExportable(key))
        }
        assertEquals(emptyMap<String, String>(), SyncPreferences.keysOfRemovedAccounts(keys, setOf(account)))
        assertEquals(keys.associateWith { account }, SyncPreferences.keysOfRemovedAccounts(keys, setOf("other@example.test")))
        assertEquals(
            SyncPreferences.fullResyncKey(calendar, "renamed"),
            SyncPreferences.renamedAccountKey(SyncPreferences.fullResyncKey(calendar, account), account, "renamed")
        )
        // One reading per key: neither type's prefix begins the other's.
        assertEquals(listOf("x"), SyncPreferences.accountNamesOfKey(SyncPreferences.fullResyncKey(calendar, "x")))
        assertEquals(listOf("x"), SyncPreferences.accountNamesOfKey(SyncPreferences.fullResyncKey(contacts, "x")))
    }
}
