package me.proton.sync.calendar

import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * An event the one-time repair reset (BlankEventRepair) is downloaded again before its unsent edit goes up (RepairHold,
 * B-113, 2.2.10). 2.2.9 counted on the run's download reaching it first; when that download missed it (a failed request,
 * a failed listing, an event outside a custom range), the upload sent the blank or stale row over Proton's title,
 * description and location. Every download looks at such a row now, a calendar Proton has not changed included, so the
 * wait never fails runs in a loop; a row Proton has not changed goes up without a prompt; a new occurrence made from a
 * blank or stale series takes the series' restored fields. Made-up ids and addresses at example.test only.
 */
class RepairHoldTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n")
    }

    private fun mapping(id: String, row: Long?, lastModified: Long) = RepairHold.Mapping(id, row, lastModified)

    @Test
    fun `an update of a reset event waits for its download, unless the user chose Keep mine or it only answers`() {
        assertTrue(RepairHold.waitsForDownload(RepairHold.RESET_STAMP, keepMine = false))
        assertFalse(RepairHold.waitsForDownload(RepairHold.RESET_STAMP, keepMine = true))
        // An answer to an invitation sends nothing of the event: it never waits, even for an event no key opens.
        assertFalse(RepairHold.waitsForDownload(RepairHold.RESET_STAMP, keepMine = false, answerOnly = true))
        // Once a download applied Proton's copy, it stamped Proton's change time.
        assertFalse(RepairHold.waitsForDownload(1_765_000_000L, keepMine = false))
        assertEquals(0L, RepairHold.RESET_STAMP)
    }

    @Test
    fun `a new occurrence waits while its series is reset, made from the series' row as it is`() {
        assertTrue(RepairHold.occurrenceWaits(RepairHold.RESET_STAMP))
        assertFalse(RepairHold.occurrenceWaits(1_765_000_000L))
        // A new event, or an occurrence whose series has no mapping, has nothing to wait for.
        assertFalse(RepairHold.occurrenceWaits(null))
    }

    @Test
    fun `the download fetches by id the reset rows with an unsent edit that its own fetch did not bring`() {
        val mappings = listOf(
            mapping("reset-dirty-missed", 1, RepairHold.RESET_STAMP),
            mapping("reset-dirty-fetched", 2, RepairHold.RESET_STAMP),
            mapping("reset-clean", 3, RepairHold.RESET_STAMP),
            mapping("applied-dirty", 4, 1_765_000_000L),
            mapping("reset-no-row", null, RepairHold.RESET_STAMP),
            mapping("reset-dirty-held", 6, RepairHold.RESET_STAMP),
        )
        val dirty = setOf(1L, 2L, 4L, 6L)
        assertEquals(
            listOf("reset-dirty-missed"),
            RepairHold.pendingIds(mappings, fetchedIds = setOf("reset-dirty-fetched"), dirtyRowIds = dirty) { it == "reset-dirty-held" }
        )
        // Without a fetch at all (the listing failed, or the calendar is outside the window), every such row is fetched.
        assertEquals(
            listOf("reset-dirty-missed", "reset-dirty-fetched", "reset-dirty-held"),
            RepairHold.pendingIds(mappings, emptySet(), dirty)
        )
        assertEquals(emptyList<String>(), RepairHold.pendingIds(mappings, emptySet(), emptySet()))
    }

    @Test
    fun `an event gone from Proton is left to the deletion pass, any other failure fails the run`() {
        assertTrue(RepairHold.eventGone(404, null))
        assertTrue(RepairHold.eventGone(422, "{\"Code\":2501,\"Error\":\"Made-up\"}"))
        assertFalse(RepairHold.eventGone(422, "{\"Code\":25010,\"Error\":\"Made-up\"}"))
        assertFalse(RepairHold.eventGone(503, null))
        assertEquals(
            "An event edited on this phone could not be downloaded again before its upload, so the edit was not sent yet: HTTP 503",
            RepairHold.fetchFailedReason(503)
        )
        assertEquals(R.string.error_server_error, SyncNotificationHelper.friendlyMessageRes(RepairHold.fetchFailedReason(503), true))
    }

    private val shared = listOf("Planning", "Made-up notes", "Room 1", "1765000000000", "1765003600000", null, "0", null, null, null,
        "Europe/Berlin", "1", "0")

    @Test
    fun `a reset row whose Proton copy is still the phone's goes up without a prompt, any change asks as before`() {
        val baseline = EventConflictGuard.fingerprintOf(shared)
        val guests = setOf("guest@example.test")
        assertTrue(RepairHold.unchangedOnProton(baseline, shared, guests, guests))
        // Proton changed a shared field (the blank row of a missing key reads as a change too: Proton has the title).
        assertFalse(RepairHold.unchangedOnProton(baseline, shared.toMutableList().apply { this[0] = "Planning moved" }, guests, guests))
        assertFalse(RepairHold.unchangedOnProton(EventConflictGuard.fingerprintOf(shared.toMutableList().apply { this[0] = null }), shared, guests, guests))
        // Proton changed the guests, which the fingerprint leaves out, or the phone did: the collision guard decides.
        assertFalse(RepairHold.unchangedOnProton(baseline, shared, guests + "new@example.test", guests))
        // Without a baseline nothing is known.
        assertFalse(RepairHold.unchangedOnProton(null, shared, guests, guests))
        // Empty and absent read the same, as in the fingerprint.
        assertTrue(RepairHold.unchangedOnProton(baseline, shared.toMutableList().apply { this[5] = "" }, guests, guests))
    }

    @Test
    fun `the guests compared are real addresses, lowercased, without this account's own rows`() {
        val own = setOf("me@example.test")
        assertEquals(
            setOf("guest@example.test"),
            RepairHold.guests(listOf(" Guest@Example.test", "ME@example.test", "Me Myself", null, "guest@example.test"), own)
        )
    }

    @Test
    fun `a new occurrence takes the series' restored fields only where it still holds the series' old ones`() {
        // Made from a series a missing key left blank: no title, no description, no location.
        assertEquals(
            mapOf(0 to "Planning", 1 to "Made-up notes", 2 to "Room 1"),
            RepairHold.copiedFields(listOf(null, "", null), listOf("", null, null), listOf("Planning", "Made-up notes", "Room 1"))
        )
        // Made from a stale series: the stale values go, a location the user typed for this occurrence stays.
        assertEquals(
            mapOf(0 to "Planning moved"),
            RepairHold.copiedFields(listOf("Planning", "", "Room 7"), listOf("Planning", "", "Room 1"), listOf("Planning moved", "", "Room 2"))
        )
        // The series did not change: nothing to give.
        assertEquals(emptyMap<Int, String?>(), RepairHold.copiedFields(listOf("Planning", null, null), listOf("Planning", null, null), listOf("Planning", "", " ")))
        // Proton's series has no description any more: the copied one goes too.
        assertEquals(mapOf(1 to null), RepairHold.copiedFields(listOf("Planning", "Old notes", null), listOf("Planning", "Old notes", null), listOf("Planning", null, null)))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `the repair leaves its mark, and a download always stamps above it`() {
        val repair = squash(code(body("private suspend fun runBlankEventRepair(")))
        assertTrue(repair, repair.contains("calendarEventSyncDao.upsert(m.copy(lastModified = RepairHold.RESET_STAMP, cachedModifyTime = null))"))
        val fetched = squash(code(body("private fun buildFetchedMapping(")))
        assertTrue(fetched, fetched.contains(
            "lastModified = event.changeTime.takeIf { it > RepairHold.RESET_STAMP } ?: (RepairHold.RESET_STAMP + 1),"
        ))
    }

    @Test
    fun `the upload holds such a row before it reads or builds anything, and fails no run for it`() {
        val modified = squash(code(body("private suspend fun uploadModifiedEvent(")))
        val hold = modified.indexOf("uploadHold(account, uploadContext, existingMapping, seriesMapping, androidEventId, syncResult)?.let { return it }")
        assertTrue(modified, hold > modified.indexOf("val existingMapping = calendarEventSyncDao.getByAndroidId(account.name, androidEventId)"))
        assertTrue(modified, hold < modified.indexOf("val parts = buildIcalParts("))
        assertTrue(modified, modified.contains(
            "val seriesMapping = if (existingMapping == null) row.originalId?.let { calendarEventSyncDao.getByAndroidId(account.name, it) } else null"
        ))
        val gate = squash(code(body("private fun uploadHold(")))
        assertTrue(gate, gate.contains(
            "val resetWait = if (mapping != null) { RepairHold.waitsForDownload( mapping.lastModified, " +
                "keepMine = EventConflictGuard.isLocalWins(context, account.name, mapping.protonEventId), " +
                "answerOnly = mapping.cachedIsOrganizer == 0 ) } else RepairHold.occurrenceWaits(seriesMapping?.lastModified)"
        ))
        assertTrue(gate, gate.contains(
            "synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ } return UploadOutcome.RETRY }"
        ))
        // The repair's hold comes first: a calendar whose defaults are unknown must not count it as that failure.
        assertTrue(gate, gate.indexOf("RepairHold.waitsForDownload(") < gate.indexOf("DefaultReminders.holdsUpload("))
        // No failed run and no cursor cleared for it: every download looks at such a row itself (applyRepairPendingOnSkip),
        // so an event that cannot be applied no longer fails every other sync and downloads its whole calendar again.
        val repairPart = gate.substringBefore("val settings = uploadContext.settingsRead")
        assertFalse(repairPart, repairPart.contains("numIoExceptions") || repairPart.contains("recordSwallowedFailure"))
        assertFalse(adapter.contains("repairNotLookedAt") || adapter.contains("wasLookedAt") || adapter.contains("RepairHold.beginRun"))
        // Every create and update passes there: the series of a cancelled occurrence too (uploadCancelledOccurrenceParent;
        // since 2.2.10 a guest's series only for its own change, one behind a collision prompt not yet, GuestExclusions, and
        // one whose EXDATE set holds no date only for its own change, B-119, parentUpdateGoes).
        val parent = squash(code(body("private suspend fun uploadCancelledOccurrenceParent(")))
        assertTrue(parent, parent.contains(
            "val outcome = before ?: if (!parentUpdateGoes(provider, parentId, exdates.size, guest)) UploadOutcome.DONE else uploadModifiedEvent("
        ))
    }

    @Test
    fun `a calendar Proton has not changed still fetches and applies its reset rows with an unsent edit`() {
        val sync = squash(code(body("private suspend fun syncCalendarEvents(")))
        val skip = sync.substringAfter("if (wouldSkip) {").substringBefore("if (forceRefetch) {")
        assertTrue(skip, skip.contains(
            "applyRepairPendingOnSkip(account, provider, calInfo, androidCalId, calKeys, calPassphrases, syncResult, isExternalCalendar, calLogName) return"
        ))
        // A plain function there: a suspension point in syncCalendarEvents grows its state machine by a sixth.
        assertTrue(squash(code(body("private fun applyRepairPendingOnSkip("))).contains(
            "= runBlocking { noteUnchanged(account.name, calInfo.id) " +
                "repairPendingOnSkip(account, provider, calInfo, androidCalId, calKeys, calPassphrases, syncResult, " +
                "isExternalCalendar, calLogName)"
        ))
        assertFalse(adapter.contains("suspend fun applyRepairPendingOnSkip("))
        val onSkip = squash(code(body("private suspend fun repairPendingOnSkip(")))
        // Cheap for a calendar without reset rows: one count, then the dirty rows, all before any request to Proton.
        val count = onSkip.indexOf("if (calendarEventSyncDao.countWithLastModified(account.name, calInfo.id, RepairHold.RESET_STAMP) == 0) return")
        assertTrue(onSkip, count >= 0)
        assertTrue(onSkip, onSkip.indexOf("if (pending.isEmpty()) return") in count until onSkip.indexOf("readCalendarSettings("))
        assertTrue(onSkip, onSkip.contains("emptySet(), dirty + parentsOfRows(provider, dirty)"))
        assertTrue(onSkip, onSkip.contains(
            "val fetched = fetchRepairPending(account, provider, calInfo, calLogName, mappings, emptyList(), ctx, syncResult)"
        ))
        assertTrue(onSkip, onSkip.contains(
            "applyFetchedEvents( account, provider, calInfo, androidCalId, calKeys, calPassphrases, syncResult, " +
                "isExternalCalendar, calLogName, fetched, mappings, ctx )"
        ))
        // The calendar's cursor is left as it is there: nothing in it changed on Proton.
        assertFalse(onSkip, onSkip.contains("persistModelEventId(") || onSkip.contains("resetCalendarCursor("))
        val dao = File("src/main/java/me/proton/sync/db/daos/SyncDaos.kt").readText()
        assertTrue(dao.contains("AND last_modified = :lastModified"))
    }

    @Test
    fun `a dirty reset row whose Proton copy is unchanged is stamped before the collision guard sees it, its baseline kept`() {
        val apply = squash(code(body("private suspend fun applyFetchedEvents(")))
        val stamp = apply.indexOf(
            "if (existing != null && stampsUnchangedReset(account, provider, calInfo, androidCalId, calKeys, calPassphrases, " +
                "isExternalCalendar, calLogName, event, existing, ctx) ) continue"
        )
        assertTrue(apply, stamp > apply.indexOf("!isRetimeDue(existing, ctx, provider) ) {"))
        assertTrue(apply, stamp < apply.indexOf("val collision = classifyLocalCollision("))
        val stamps = squash(code(body("private fun stampsUnchangedReset(")))
        assertTrue(stamps, stamps.contains(
            "if (existing.lastModified != RepairHold.RESET_STAMP || rowId !in ctx.locallyDirtyIds) return false"
        ))
        assertTrue(stamps, stamps.contains(
            "if (EventConflictGuard.isHeld(context, account.name, event.id) || EventConflictGuard.isLocalWins(context, account.name, event.id)) { return false }"
        ))
        assertTrue(stamps, stamps.contains(
            // With what the copy proves gone, which the download empties (B-036, 2.2.10): the columns as the download leaves them.
            "asWritten = CalendarMapper.sharedValuesAsWritten(vEvent, androidCalId, event.id, account.name, downloaded.times, current, proof),"
        ))
        // And as the download holds that proof for the row (CTS-1, 2.2.10): an RDATE the phone made, read with the rest of
        // the row, stays as written and never reads as a change on Proton.
        assertTrue(stamps, stamps.contains(
            "val proof = ClearedFields.forRow(downloaded.proof, readOnlyFeed = calInfo.type != 0, lastCopy = EventCarryOver.of(existing)) { " +
                "!current.getOrNull(EventConflictGuard.COLUMN_RDATE).isNullOrBlank() }"
        ))
        assertTrue(stamps, stamps.contains("protonGuests = RepairHold.guests(CalendarMapper.attendeeEmails(vEvent), own),"))
        assertTrue(stamps, stamps.contains("phoneGuests = RepairHold.guests(phoneGuests.map { it.email }, own)"))
        // Proton's stamps and caches, the row's own baseline and re-time mark: the row was not written. Since 2.2.10 its
        // guest baseline too, while one is recorded (GuestBaseline).
        assertTrue(stamps, stamps.contains(
            "val stamped = fetched.copy( sharedFingerprint = existing.sharedFingerprint, cachedTimes = existing.cachedTimes, " +
                "syncTag = existing.syncTag, guestFingerprint = existing.guestFingerprint ?: fetched.guestFingerprint, " +
                "personalBaseline = existing.personalBaseline )"
        ))
        assertFalse(stamps, stamps.contains("writeFetchedEventRows(") || stamps.contains("applyBatch("))
        assertFalse(adapter.contains("suspend fun stampsUnchangedReset("))
        // The shared columns as a download writes them: the mapper's own values, never a copy of its rules.
        val written = squash(code(File("src/main/java/me/proton/sync/calendar/CalendarMapper.kt").readText()
            .substringAfter("internal fun sharedValuesAsWritten(").substringBefore("\n    }\n")))
        assertTrue(written, written.contains(
            "val values = buildEventValues(vEvent, androidCalendarId, protonEventId, accountName, parentSyncId = \"\", times = times)"
        ))
        assertTrue(written, written.contains("return EventConflictGuard.SHARED_COLUMNS.mapIndexed { i, column ->"))
    }

    @Test
    fun `a re-applied reset series gives its new occurrences on the phone its restored fields`() {
        val apply = squash(code(body("private suspend fun applyFetchedEvents(")))
        // The row writer gets the mapping and tells a reset series by it (2.2.10: the reminders this member cleared too).
        assertTrue(apply, apply.contains("processedCount = processedCount, existing = existing )"))
        val write = squash(code(body("private fun writeFetchedEventRows(")))
        assertTrue(write, write.contains("val refillsOccurrences = existing?.lastModified == RepairHold.RESET_STAMP"))
        val before = write.indexOf("val seriesBefore = if (refillsOccurrences && effectiveExistingId != null &&")
        val batch = write.indexOf("val results = applyToRow(provider, ops, effectiveExistingId)")
        assertTrue(write, before in 0 until batch)
        assertTrue(write, write.indexOf("refillCopiedOccurrences(provider, account, effectiveExistingId, seriesBefore)") > batch)
        val refill = squash(code(body("private fun refillCopiedOccurrences(")))
        // Only the occurrences made on the phone and not sent yet, never a cancelled one, written as the sync adapter.
        for (part in listOf(
            "Events.ORIGINAL_ID} = ? AND", "Events.DIRTY} = 1 AND", "Events.DELETED} = 0 AND", "Events._SYNC_ID} IS NULL AND",
            "Events.STATUS} != ", "Events.STATUS_CANCELED})"
        )) {
            assertTrue(part, refill.contains(part))
        }
        assertTrue(refill, refill.contains("val refill = RepairHold.copiedFields(fields, seriesBefore, seriesAfter)"))
        assertTrue(refill, refill.contains("SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), rowId"))
        assertFalse(refill, refill.contains("Events.DIRTY, 0") || refill.contains("put(CalendarContract.Events.DIRTY"))
        assertFalse(adapter.contains("suspend fun refillCopiedOccurrences(") || adapter.contains("suspend fun readTextFields("))
    }

    @Test
    fun `the download fetches the missed ones by id before it applies, the series of an edited occurrence included`() {
        val sync = squash(code(body("private suspend fun syncCalendarEvents(")))
        assertTrue(sync, sync.contains(
            "val toApply = filteredEvents + fetchRepairPending(account, provider, calInfo, calLogName, existingEventMappings, filteredEvents, applyCtx, syncResult)"
        ))
        assertTrue(sync, sync.contains("isExternalCalendar, calLogName, toApply, existingEventMappings, applyCtx )"))
        val fetch = squash(code(body("private fun fetchRepairPending(")))
        assertTrue(fetch, fetch.contains("val waiting = ctx.locallyDirtyIds + parentsOfRows(provider, ctx.locallyDirtyIds)"))
        assertTrue(fetch, fetch.contains("EventConflictGuard.isHeld(context, account.name, it) || EventConflictGuard.isLocalWins(context, account.name, it)"))
        assertTrue(fetch, fetch.contains("if (!response.isSuccessful && RepairHold.eventGone(response.code(), errorBody)) {"))
        assertEquals(fetch, 2, Regex(Regex.escape("repairFetchFailed(")).findAll(fetch).count())
        val failed = squash(code(body("private fun repairFetchFailed(")))
        assertTrue(failed, failed.contains(
            "ctx.retryCalendar.set(true) synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ } " +
                "SyncUtils.recordSwallowedFailure(\"calendar\", account.name, RepairHold.fetchFailedReason(httpCode), cause)"
        ))
        assertFalse(adapter.contains("suspend fun repairFetchFailed("))
        assertFalse(adapter.contains("suspend fun parentsOfRows("))
        // No suspension point is added to syncCalendarEvents, which sits near the coroutine size limits.
        assertFalse(adapter.contains("suspend fun fetchRepairPending("))
    }

    @Test
    fun `no query marks every event of an account as reset`() {
        // 2.2.10: the stamp 0 is the repair's mark, set one event at a time with its cached modify time cleared
        // (runBlankEventRepair). CalendarEventSyncDao.resetAllLastModified, never called, would have marked every event of
        // the account at once, and every edit of each would have waited for a download to re-apply it.
        val daos = code(File("src/main/java/me/proton/sync/db/daos/SyncDaos.kt").readText())
        assertFalse(daos.contains("fun resetAllLastModified("))
        assertFalse(daos, Regex("""(?i)SET\s+last_modified\s*=\s*0\b""").containsMatchIn(daos))
        val repair = squash(code(body("private suspend fun runBlankEventRepair(")))
        assertTrue(repair, repair.contains("calendarEventSyncDao.upsert(m.copy(lastModified = RepairHold.RESET_STAMP, cachedModifyTime = null))"))
    }
}
