package me.proton.sync.calendar

import android.provider.CalendarContract
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncPreferences
import me.proton.sync.calendar.StartOverEvents.Link
import me.proton.sync.calendar.StartOverEvents.Mark
import me.proton.sync.calendar.StartOverEvents.Row
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The first calendar syncs after a start-over (2.2.10): every event on the phone gets its mapping back before it is
 * downloaded or sent, so that nothing changed on the phone is lost, sent twice or sent over a newer copy unasked.
 */
class StartOverEventsTest {

    private val hour = 60L * 60 * 1000

    /** The last clean sync ended at this time (ms). */
    private val lastSync = 1_797_000_000_000L

    /** Until when the phone is known to have had Proton's copies then: a day earlier, in seconds. */
    private val before = (lastSync - 24 * hour) / 1000

    private fun row(id: Long, protonId: String, dirty: Boolean = false, deleted: Boolean = false) = Row(id, protonId, dirty, deleted)

    /** The links of [rows], none of whose events is gone from Proton. */
    private fun links(rows: List<Row>, onProton: Set<String>?, lastSyncMs: Long = lastSync, ask: Set<String> = emptySet()): List<Link> {
        val plan = StartOverEvents.plan(rows, onProton, lastSyncMs, ask)
        assertEquals(emptySet<String>(), plan.gone)
        return plan.links
    }

    @Test
    fun `every live row gets its mapping back, also one whose event is gone from Proton`() {
        assertEquals(listOf(Link(1, "a", before), Link(2, "b", before)), links(listOf(row(1, "a"), row(2, "b")), onProton = null))
        // An unchanged one that is gone: the sync's own deletion pass removes it, with its question and the answers given.
        assertEquals(
            listOf(Link(1, "a", before), Link(2, "b", before), Link(3, "c", before)),
            links(listOf(row(1, "a"), row(2, "b"), row(3, "c", dirty = true)), setOf("b", "c")),
        )
        // With the stamp of a row the repair reset: read from Proton again, wherever it lies, and its change waits for that.
        val link = code().substringAfter("suspend fun link(").substringBefore("class Copy(")
        assertTrue(link, link.contains("lastModified = RepairHold.RESET_STAMP, syncTag = tagOf(it.knownUntil), "))
        assertTrue(RepairHold.waitsForDownload(RepairHold.RESET_STAMP, keepMine = false))
        val pending = RepairHold.pendingIds(listOf(RepairHold.Mapping("a", 1, RepairHold.RESET_STAMP)), fetchedIds = emptySet(), dirtyRowIds = setOf(1))
        assertEquals("not brought by the run's own fetch", listOf("a"), pending)
    }

    @Test
    fun `a change of an event gone from Proton is asked about, and never goes up as a new event`() {
        // Its organiser cancelled the meeting there: a new event would invite every guest again.
        val plan = StartOverEvents.plan(listOf(row(1, "a", dirty = true), row(2, "b", dirty = true), row(3, "c")), setOf("b"), lastSync, emptySet())
        assertEquals(listOf(Link(1, "a", before), Link(2, "b", before), Link(3, "c", before)), plan.links)
        assertEquals("the unchanged one is judged as in any sync", setOf("a"), plan.gone)
        // Held before the mappings are there, so that no pass sees the row without its question; the answers given stand.
        val link = code().substringAfter("suspend fun link(").substringBefore("class Copy(")
        val held = link.indexOf("RemoteDeletionGuard.addPending(context, RemoteDeletionGuard.TYPE_CALENDAR, account.name, plan.gone)")
        assertTrue(link, held in 0 until link.indexOf("dao.upsertAll("))
        val prefs = FakePrefs()
        val type = RemoteDeletionGuard.TYPE_CALENDAR
        RemoteDeletionGuard.addPending(prefs, type, "bob", setOf("kept"))
        RemoteDeletionGuard.keep(prefs, type, "bob")
        RemoteDeletionGuard.addPending(prefs, type, "bob", setOf("let go"))
        RemoteDeletionGuard.approve(prefs, type, "bob")
        RemoteDeletionGuard.addPending(prefs, type, "bob", setOf("a", "kept", "let go"))
        assertEquals(setOf("a"), RemoteDeletionGuard.pendingIds(prefs, type, "bob"))
        // One held event is asked about however few there are, and an ordinary small deletion beside it is not.
        fun identity(id: String) = EventIdentity(id, "uid-$id", null, null)
        val judged = planServerDeletions(
            vanished = listOf(identity("a"), identity("x")), current = emptyList(), isExternal = false, rekeyed = emptySet(),
            held = setOf("a"), confirmed = emptySet(), serverCount = 30, mapped = (1..30).map { identity("$it") },
        )
        assertEquals(setOf("a") to setOf("x"), judged.hold to judged.deleteNow)
    }

    @Test
    fun `a deletion made here goes up, but not where Proton has nothing to delete, or a live copy is there`() {
        val deleted = row(1, "a", dirty = true, deleted = true)
        assertEquals(listOf(Link(1, "a", before)), links(listOf(deleted), setOf("a")))
        assertEquals(emptyList<Link>(), links(listOf(deleted), setOf("b")))
        assertEquals(listOf(Link(2, "a", before)), links(listOf(deleted, row(2, "a")), setOf("a")))
    }

    @Test
    fun `how long the phone had Proton's copy is known by the last clean sync, less a day`() {
        val changed = listOf(row(1, "a", dirty = true))
        assertEquals(listOf(Link(1, "a", before)), links(changed, setOf("a")))
        // No last sync known, or a question open about the event: not known. Nor for a clock that stood at 1970.
        assertEquals(listOf(Link(1, "a", 0)), links(changed, setOf("a"), lastSyncMs = 0L))
        assertEquals(listOf(Link(1, "a", 0)), links(changed, setOf("a"), ask = setOf("a")))
        assertEquals(listOf(Link(1, "a", 0)), links(changed, setOf("a"), lastSyncMs = hour))
        // Kept in the mapping until its event was read again, and read by nothing else.
        assertEquals(before, StartOverEvents.knownUntilOf(StartOverEvents.tagOf(before)))
        assertEquals(0L, StartOverEvents.knownUntilOf(StartOverEvents.tagOf(0)))
        for (other in listOf(null, "", EventRetimePlanner.RETIME_TAG, "start-over:", "start-over:x")) assertNull("$other", StartOverEvents.knownUntilOf(other))
    }

    @Test
    fun `an unsent change goes up where Proton's copy is the one the phone had, else the user is asked`() {
        // Proton changed it since, or did not say when: only a row that holds the same shared fields and guests has it.
        for (same in listOf(true, false)) {
            assertTrue(StartOverEvents.isWhatThePhoneHad(changed = before, until = before, same))
            assertTrue(StartOverEvents.isWhatThePhoneHad(changed = 1, until = before, same))
            assertEquals(same, StartOverEvents.isWhatThePhoneHad(changed = before + 1, until = before, same))
            assertEquals(same, StartOverEvents.isWhatThePhoneHad(changed = 0, until = before, same))
            assertEquals(same, StartOverEvents.isWhatThePhoneHad(changed = 1, until = 0, same))
        }
        // Without a baseline the collision guard asks (EventConflictGuard), it never overwrites; with Proton's own copy as
        // the baseline a reminder is no change of the event's.
        val protons = EventConflictGuard.fingerprintOf(listOf("Dinner", null, "Sample Street 1"))
        val row = EventConflictGuard.fingerprintOf(listOf("Dinner", "", "Sample Street 1"))
        assertEquals(EventConflictGuard.Resolution.CONFLICT, EventConflictGuard.classify(null, row))
        assertEquals(EventConflictGuard.Resolution.PERSONAL_ONLY, EventConflictGuard.classify(protons, row))
    }

    @Test
    fun `the guests hear of a change they can see, and of nothing else`() {
        val guests = setOf("bo@example.test", "cy@example.test")
        fun mailed(baseline: String?, row: String) = planInviteRecipients(
            previous = guests, current = guests, own = emptySet(), prevSent = guests, prevFailed = emptySet(), sendInvites = true,
            sendUpdates = true, sendCancellations = true, sharedChanged = baseline == null || baseline != row, onServer = guests,
        )
        val protons = EventConflictGuard.fingerprintOf(listOf("Dinner"))
        // A mapping without a baseline counts as a change of the event's: a reminder set on the phone mailed everybody.
        assertEquals(guests, mailed(null, protons).updatees)
        assertTrue(mailed(protons, protons).isEmpty)
        assertEquals(guests, mailed(protons, EventConflictGuard.fingerprintOf(listOf("Supper"))).updatees)
        // So the download gives the mapping Proton's copy as its baseline, guests too, before anything judges the row.
        val adapter = code("calendar/CalendarSyncAdapter.kt")
        assertTrue(adapter.contains(
            "for (event in SingleEditLinks.seriesFirst(filteredEvents)) { processedCount++ " +
                "val existing = StartOverEvents.known(provider, androidCalId, calInfo.type, event, existingEventMappings[event.id], " +
                "locallyDirtyIds, userAddressEmails, calendarMemberEmail) { decryptAndParseVEvent(account, event, calKeys, calPassphrases, " +
                "isExternalCalendar, calLogName).run { StartOverEvents.Copy(vEvent, times, proof) } } " +
                "if (existing != null && event.changeTime > 0 && existing.lastModified >= event.changeTime &&"
        ))
        val known = code().substringAfter("fun known(").substringBefore("fun isWhatThePhoneHad(")
        for (step in listOf(
            // A mapping of any other sync is left as it is, before anything is read.
            "val until = knownUntilOf(mapping?.syncTag) ?: return mapping",
            "if (mapping.lastModified != RepairHold.RESET_STAMP || rowId !in dirty) return mapping",
            "if (!protons.proof.whole) return mapping",
            "if (!isWhatThePhoneHad(event.changeTime, until, same)) return mapping",
            "mapping.copy( syncTag = null, sharedFingerprint = shared, guestFingerprint = ",
            "} catch (e: Exception) {",
        )) assertTrue("$step: $known", known.contains(step))
    }

    /** The columns of EventConflictGuard.SHARED_COLUMNS a copy writes ([copy], by column) over a row's [row], as the mapper reads them. */
    private fun asWritten(copy: Map<String, String?>, row: List<String?>): List<String?> =
        EventConflictGuard.SHARED_COLUMNS.mapIndexed { i, column -> CalendarMapper.sharedValueAsWritten(column, column in copy, copy[column], row[i]) }

    @Test
    fun `an edited occurrence deleted on the phone before the start-over goes up deleted, Proton's copy being no cancelled one`() {
        // A moved occurrence of a weekly meeting, made on the phone (its STATUS as the calendar app left it: none) and sent:
        // the create leaves the calendar's card out, so Proton's copy holds no STATUS (review finding R13-CAL-3). Then the
        // key is lost, and the user deletes that occurrence before "Set up again": AOSP's Calendar and Etar cancel its row.
        val columns = EventConflictGuard.SHARED_COLUMNS.toList()
        val status = columns.indexOf(CalendarContract.Events.STATUS)
        val synced = listOf<String?>("Made-up meeting", null, null, "1797000000000", "1797003600000", null, "0", null, null, null, "Europe/Berlin", null, "0")
        val cancelled = synced.toMutableList().also { it[status] = CalendarContract.Events.STATUS_CANCELED.toString() }
        val copy = columns.filter { it != CalendarContract.Events.STATUS }.associateWith { synced[columns.indexOf(it)] }
        fun fingerprint(values: List<String?>) = EventConflictGuard.fingerprintOf(values)

        // Proton has the occurrence, not cancelled: the row is not as Proton has it (StartOverEvents.known's "same").
        val protons = asWritten(copy, cancelled)
        assertEquals(CalendarContract.Events.STATUS_CONFIRMED.toString(), protons[status])
        val same = fingerprint(protons) == fingerprint(cancelled)
        assertFalse(same)
        // Not changed on Proton since the last clean sync, less a day: its copy is the baseline, and the deletion goes up, the
        // series' update first (CancelledSingleEdits), the repair's own look (stampsUnchangedReset) letting it through.
        assertTrue(StartOverEvents.isWhatThePhoneHad(changed = before - 60, until = before, same))
        val baseline = fingerprint(protons)
        assertEquals(
            CancelledSingleEdits.Action.DELETE,
            CancelledSingleEdits.action(mapped = true, syncId = "made-up-edit", rowFingerprint = fingerprint(cancelled), baseline = baseline, organizer = 1)
        )
        assertTrue(RepairHold.unchangedOnProton(baseline, asWritten(copy, cancelled), protonGuests = emptySet(), phoneGuests = emptySet()))
        // Changed there since: no baseline is known, and the collision guard asks.
        assertFalse(StartOverEvents.isWhatThePhoneHad(changed = before + 60, until = before, same))
        assertEquals(EventConflictGuard.Resolution.CONFLICT, EventConflictGuard.classify(null, fingerprint(cancelled)))

        // Through that finding the copy's missing STATUS took the row's: the same as the row, Proton's own cancelled single
        // edit, settled with nothing sent. Proton, the other devices and the guests kept the occurrence the user deleted.
        val before13 = columns.mapIndexed { i, column -> if (column in copy) copy[column] else cancelled[i] }
        assertEquals(fingerprint(before13), fingerprint(cancelled))
        assertEquals(
            CancelledSingleEdits.Action.SETTLE,
            CancelledSingleEdits.action(true, "made-up-edit", fingerprint(cancelled), fingerprint(before13), organizer = 1)
        )

        // Any other row keeps its own STATUS where the copy has none: a reminder set on the phone is still no change of the event.
        for (own in listOf(null, CalendarContract.Events.STATUS_TENTATIVE.toString(), CalendarContract.Events.STATUS_CONFIRMED.toString())) {
            val row = synced.toMutableList().also { it[status] = own }
            assertEquals("$own", fingerprint(row), fingerprint(asWritten(copy, row)))
        }
        // Proton's own cancelled single edit says so in its copy: as Proton has it, settled.
        val protonsCancelled = copy + (CalendarContract.Events.STATUS to CalendarContract.Events.STATUS_CANCELED.toString())
        assertEquals(fingerprint(cancelled), fingerprint(asWritten(protonsCancelled, cancelled)))
        // A copy that is confirmed in so many words was told apart before too.
        val protonsConfirmed = copy + (CalendarContract.Events.STATUS to CalendarContract.Events.STATUS_CONFIRMED.toString())
        assertEquals(baseline, fingerprint(asWritten(protonsConfirmed, cancelled)))
    }

    @Test
    fun `the mapper reads every shared column through that one rule, for the start-over and the repair alike`() {
        val mapper = source("calendar/CalendarMapper.kt")
        val written = mapper.substringAfter("internal fun sharedValuesAsWritten(").substringBefore("\n    }\n").replace(Regex("\\s+"), " ")
        assertTrue(written, written.contains(
            "return EventConflictGuard.SHARED_COLUMNS.mapIndexed { i, column -> " +
                "sharedValueAsWritten(column, values.containsKey(column), values.getAsString(column), current.getOrNull(i)) }"
        ))
        val known = code().substringAfter("fun known(").substringBefore("fun isWhatThePhoneHad(")
        assertTrue(known, known.contains("CalendarMapper.sharedValuesAsWritten(protons.event, androidCalId, event.id, mapping.accountName, protons.times, row, proof)"))
    }

    @Test
    fun `of two copies of an event the changed one is linked`() {
        val rows = listOf(row(1, "a"), row(2, "a", dirty = true), row(3, "a", dirty = true, deleted = true), row(4, "b"), row(5, "b"))
        assertEquals(listOf(Link(2, "a", before), Link(4, "b", before)), links(rows, setOf("a", "b")))
        assertEquals(links(rows, setOf("a", "b")).toSet(), links(rows.reversed(), setOf("a", "b")).toSet())
    }

    @Test
    fun `Proton's list is needed only for a changed row, and never guessed`() {
        assertEquals(1, links(listOf(row(1, "a")), null).size)
        assertThrows(IllegalArgumentException::class.java) {
            StartOverEvents.plan(listOf(row(1, "a", dirty = true)), null, lastSync, emptySet())
        }
        val link = code().substringAfter("suspend fun link(").substringBefore("private fun readRows(")
        assertTrue(link, link.contains("val onProton = if (rows.none { it.changed }) null else { idsOnProton() ?: throw IOException("))
    }

    @Test
    fun `the mark keeps the last sync and the calendars done, and reads anything odd as not known`() {
        val mark = StartOverEvents.decode(StartOverEvents.encode(Mark(lastSync, setOf(7, 3))))!!
        assertEquals(lastSync, mark.lastSyncMs)
        assertEquals(setOf(3L, 7L), mark.linked)
        assertEquals("$lastSync;3,7", StartOverEvents.encode(mark))
        assertEquals("$lastSync;;2", StartOverEvents.encode(Mark(lastSync, emptySet(), tries = 2)))
        assertEquals(2, StartOverEvents.decode("$lastSync;;2")!!.tries)
        assertNull(StartOverEvents.decode(null))
        for (odd in listOf("", ";", "x;y", "-5;", "true", ";;x", ";;-1")) {
            assertEquals(odd, 0L, StartOverEvents.decode(odd)!!.lastSyncMs)
            assertEquals(odd, emptySet<Long>(), StartOverEvents.decode(odd)!!.linked)
            assertEquals(odd, 0, StartOverEvents.decode(odd)!!.tries)
        }
    }

    @Test
    fun `a new mark takes the last clean sync, also after a start-over that was cut short`() {
        val prefs = FakePrefs()
        val lastKey = SyncPreferences.lastSyncKey("bob", "calendar")
        val key = SyncPreferences.startOverEventsKey("bob")
        fun mark(now: Long = lastSync + 5 * hour) = StartOverEvents.decode(StartOverEvents.newMark(prefs, "bob", now))!!
        prefs.values[SyncPreferences.blankEventRepairKey("bob")] = true
        assertEquals(0L, mark().lastSyncMs)
        prefs.values[lastKey] = lastSync
        assertEquals(lastSync, mark().lastSyncMs)
        assertEquals(lastSync, mark(now = lastSync).lastSyncMs)
        // The clock ran ahead then and was set back since: how far ahead, nobody knows.
        assertEquals(0L, mark(now = lastSync - 1).lastSyncMs)
        // The first try dropped the time and kept it in its mark; the next one finds it there and starts from no calendar.
        prefs.values.remove(lastKey)
        prefs.values[key] = StartOverEvents.encode(Mark(lastSync, setOf(3)))
        assertEquals(lastSync, mark().lastSyncMs)
        assertEquals(emptySet<Long>(), mark().linked)
        // A later clean sync counts, not an old mark.
        prefs.values[lastKey] = lastSync + hour
        assertEquals(lastSync + hour, mark().lastSyncMs)
        // While the repair of blank events has not run, a row may be blank where Proton's event is not.
        prefs.values.remove(SyncPreferences.blankEventRepairKey("bob"))
        assertEquals(0L, mark().lastSyncMs)
    }

    @Test
    fun `until its calendar is linked no change of an event Proton knows leaves the phone`() {
        val mark = Mark(lastSync, setOf(3))
        fun row(cal: Long, syncId: String? = null, series: String? = null) =
            DirtyRow(androidEventId = 1, androidCalId = cal, deleted = 0, syncId = syncId, originalSyncId = series)
        assertTrue(StartOverEvents.waits(row(4, syncId = "a"), mark))
        assertTrue("an occurrence of a series", StartOverEvents.waits(row(4, series = "a"), mark))
        assertFalse("a new event", StartOverEvents.waits(row(4), mark))
        assertFalse(StartOverEvents.waits(row(4, syncId = "", series = ""), mark))
        assertFalse("linked", StartOverEvents.waits(row(3, syncId = "a"), mark))
    }

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private fun code(path: String = "calendar/StartOverEvents.kt"): String = source(path).replace(Regex("(?s)/\\*.*?\\*/"), " ")
        .replace(Regex("(?m)(^|\\s)//.*$"), " ").replace(Regex("\\s+"), " ")

    @Test
    fun `the sync links before it reads the mappings, and holds before it reads what goes up`() {
        val adapter = code("calendar/CalendarSyncAdapter.kt")
        assertTrue(adapter.contains(
            "StartOverEvents.link(context, account, provider, calendarEventSyncDao, calInfo.id, androidCalId) " +
                "{ fetchAllEventIds(account, calInfo, calLogName) } " +
                "val existingEventMappings = calendarEventSyncDao.getAllByCalendar(account.name, calInfo.id) .associateBy { it.protonEventId }"
        ))
        val dirty = adapter.substringAfter("private suspend fun readDirtyRows(").substringBefore("private fun queryDirtyEvents(")
        val held = dirty.indexOf("StartOverEvents.hold(context, account.name, dirtyRows)")
        assertTrue(held > dirty.indexOf("dirtyRows.add(DirtyRowReader.read("))
        assertTrue(held < dirty.indexOf("if (heldProtonIds.isNotEmpty() && dirtyRows.isNotEmpty()) {"))
        // And the calendars before the run reads which row each of them has.
        assertTrue(adapter.contains(
            "StartOverEvents.linkCalendars(context, account, provider, calendarSyncDao, calendars) " +
                "{ fetchAllEventIds(account, it, \"calendar \${it.id.take(8)}\") } " +
                "val shown = calendarsOfThisPhone(account, provider, calendars, includeExternal, syncResult) " +
                "val existingCalMappings = calendarSyncDao.getAllByAccount(account.name) .associateBy { it.protonCalendarId }"
        ))
        // Nothing kept about an event is swept because the event has no mapping yet.
        assertTrue(adapter.contains(
            "val marked = RemoteDeletionGuard.rekeyedIds(context, account.name) if (marked.isEmpty() || StartOverEvents.linking(context, account.name)) return"
        ))
        assertTrue(adapter.contains("val settled = StartOverEvents.settled(context, account.name, EventConflictGuard.settledLocalWins(marked, rowOf, "))
        assertEquals("each a line of its own, two of them for a calendar switched off on this phone", 9, Regex("StartOverEvents\\.").findAll(adapter).count())
    }

    @Test
    fun `a calendar is told by its events, whatever it is called now`() {
        val onPhone = mapOf(5L to setOf("a1", "a2", "a3"), 6L to setOf("b1"), 7L to setOf("gone"))
        // Proton lists them the other way round, one is new, and one has more events than the phone.
        assertEquals(
            mapOf("A" to 5L, "B" to 6L),
            StartOverEvents.matchCalendars(onPhone, mapOf("B" to setOf("b1", "b2"), "N" to setOf("n1"), "A" to setOf("a1", "a2", "a3", "a4"))),
        )
        // Each once, by the most events: an event that changed its calendar does not take the other one along.
        assertEquals(
            mapOf("A" to 5L),
            StartOverEvents.matchCalendars(mapOf(5L to setOf("a1", "a2"), 6L to setOf("a3")), mapOf("A" to setOf("a1", "a2", "a3"))),
        )
        assertEquals(
            mapOf("A" to 5L, "B" to 6L),
            StartOverEvents.matchCalendars(mapOf(5L to setOf("a1", "a2"), 6L to setOf("a3", "b1")), mapOf("A" to setOf("a1", "a2", "a3"), "B" to setOf("b1"))),
        )
        assertEquals(emptyMap<String, Long>(), StartOverEvents.matchCalendars(onPhone, emptyMap()))
        assertEquals(emptyMap<String, Long>(), StartOverEvents.matchCalendars(emptyMap(), mapOf("A" to setOf("a1"))))
    }

    @Test
    fun `a Keep mine answer stays while its event waits for its mapping`() {
        // EventConflictGuard takes an event without a mapping for one whose edit waits no longer.
        val settled = EventConflictGuard.settledLocalWins(setOf("sent", "waits", "unlinked"), rowOf = mapOf("sent" to 1L, "waits" to 2L), unsent = setOf(2L))
        assertEquals(setOf("sent", "unlinked"), settled)
        val rule = code().substringAfter("fun settled(context: Context, accountName: String, settled: Set<String>, mapped: Set<String>): Set<String> = ")
        assertTrue(rule, rule.startsWith("if (settled.isEmpty() || !linking(context, accountName)) settled else settled intersect mapped"))
        assertEquals(setOf("sent"), settled intersect setOf("sent", "waits"))
    }

    @Test
    fun `a calendar still without its match waits for a list of Proton's that could not be read`() {
        // By its name it could come down a second time, or take another's place, for good.
        assertTrue(StartOverEvents.waitsForLists(unread = 1, listed = 3, unmatched = 1, tries = 0))
        assertFalse("every calendar of the phone has its own", StartOverEvents.waitsForLists(unread = 1, listed = 3, unmatched = 0, tries = 0))
        assertFalse("all were read: it is on Proton no more, or empty there", StartOverEvents.waitsForLists(unread = 0, listed = 4, unmatched = 1, tries = 0))
        // One list Proton never gives does not hold the other calendars for good; without any list there is no network.
        assertTrue(StartOverEvents.waitsForLists(unread = 1, listed = 3, unmatched = 1, tries = StartOverEvents.MAX_TRIES - 1))
        assertFalse(StartOverEvents.waitsForLists(unread = 1, listed = 3, unmatched = 1, tries = StartOverEvents.MAX_TRIES))
        assertTrue(StartOverEvents.waitsForLists(unread = 4, listed = 0, unmatched = 1, tries = StartOverEvents.MAX_TRIES + 9))
        val calendars = code().substringAfter("suspend fun linkCalendars(").substringBefore("fun waitsForLists(")
        val waits = calendars.indexOf("if (waitsForLists(unread, listed = onProton.size, unmatched = onPhone.size - matched.size, mark.tries)) {")
        assertTrue(calendars, waits in 0 until calendars.indexOf("throw IOException("))
        assertTrue("nothing is stored before that", calendars.indexOf("throw IOException(") < calendars.indexOf("dao.upsertAll("))
        // All of them or none: the next run asks only an account without a mapped calendar.
        assertEquals(1, Regex("dao\\.upsert").findAll(calendars).count())
        assertTrue(source("db/daos/SyncDaos.kt").contains("suspend fun upsertAll(entities: List<CalendarSyncEntity>)"))
    }

    @Test
    fun `without a mark nothing is read, and what has a mapping keeps it`() {
        val code = code()
        val link = code.substringAfter("suspend fun link(").substringBefore("private fun readRows(")
        val guard = link.indexOf("val mark = markOf(context, account.name) ?: return")
        assertTrue(link, guard >= 0 && guard < link.indexOf("readRows(provider, androidCalId)") && guard < link.indexOf("dao."))
        assertTrue(link, link.contains("if (androidCalId in mark.linked) return"))
        assertTrue(link, link.contains("val links = plan.links.filter { it.protonEventId !in known }"))
        // The mark says a calendar is done only once its mappings are stored.
        assertTrue(link, link.indexOf("done(context, account, provider, androidCalId)") > link.indexOf("dao.upsertAll("))
        // The calendars once, before any of them has a mapping.
        val calendars = code.substringAfter("suspend fun linkCalendars(").substringBefore("private fun readCalendars(")
        assertTrue(calendars, calendars.contains(
            "val mark = markOf(context, account.name) ?: return if (dao.getAllByAccount(account.name).isNotEmpty()) return "
        ))
        // Nothing here writes or deletes on the phone.
        for (never in listOf("provider.delete", "provider.update", "provider.insert", "applyBatch")) assertFalse(never, code.contains(never))
    }
}
