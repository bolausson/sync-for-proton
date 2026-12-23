package me.proton.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Where the full re-sync's record is wired (B-092, 2.2.10), which a JVM test cannot run: the preparations write it before
 * they change anything and mark it ready just before their request, the Local to Remote stamps come before the bulk mark,
 * the download stamps again what it writes into a prepared row (the cancelled dates it inserts too), both uploads take
 * their rules from the record and from no run's trigger, each event is asked again right before it goes up, a same-name
 * restore opens one, and the debug verb reaches its helper.
 */
class FullResyncWiringTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    /** [text] without KDoc, block comment lines and line comments; the code lines keep their indentation. */
    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    /** The text of the function that starts with [signature], up to its closing brace at four spaces. */
    private fun body(src: String, signature: String): String {
        assertTrue("$signature not found", src.contains(signature))
        return squash(code(src.substringAfter(signature).substringBefore("\n    }\n")))
    }

    private val activity = source("settings/SyncSettingsActivity.kt")
    private val calendar = source("calendar/CalendarSyncAdapter.kt")
    private val contacts = source("contacts/ContactsSyncAdapter.kt")

    @Test
    fun `the Remote to Local preparation writes its records before its first delete, and ready before its request`() {
        val prep = body(activity, "private fun performFullResyncRemoteToLocal(")
        assertTrue(prep, prep.contains("val prepared = FullResyncPreparation.Prepared(account.name, SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL)"))
        val open = prep.indexOf("FullResyncPreparation.open(applicationContext, prepared, account, abAccount, section)")
        assertTrue(prep, open >= 0)
        for (change in listOf(
            "syncDatabase.contactSyncDao().deleteAllByAccount(account.name)",
            "syncDatabase.calendarEventSyncDao().deleteAllByAccount(account.name)",
            "contentResolver.delete(",
        )) {
            assertTrue(change, prep.indexOf(change) > open)
        }
        // Each type is marked as changing before its first change, so a failure keeps a record whose rows were touched.
        assertTrue(prep.indexOf("prepared.changing(FullResyncRecord.TYPE_CONTACTS)") in open until prep.indexOf("syncDatabase.contactSyncDao().deleteAllByAccount("))
        assertTrue(prep.indexOf("prepared.changing(FullResyncRecord.TYPE_CALENDAR)") in open until prep.indexOf("syncDatabase.calendarEventSyncDao().deleteAllByAccount("))
        val ready = prep.indexOf("FullResyncPreparation.readyAll(applicationContext, prepared)")
        assertTrue(prep, ready > prep.lastIndexOf("contentResolver.delete(") && ready < prep.indexOf("ContentResolver.requestSync("))
        assertTrue(prep, prep.indexOf("FullResyncPreparation.failed(applicationContext, prepared)") > prep.indexOf("} catch (e: Exception) {"))
    }

    @Test
    fun `the Local to Remote preparation stamps every event before the bulk mark, and each type is ready before its request`() {
        val prep = body(activity, "private fun performFullResyncLocalToRemote(")
        assertTrue(prep, prep.contains("val prepared = FullResyncPreparation.Prepared(account.name, SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE)"))
        val open = prep.indexOf("FullResyncPreparation.open(applicationContext, prepared, account, abAccount, section)")
        assertTrue(prep, open >= 0)
        val contactsMark = prep.indexOf("android.provider.ContactsContract.RawContacts.CONTENT_URI, values,")
        assertTrue(prep, contactsMark > prep.indexOf("prepared.changing(FullResyncRecord.TYPE_CONTACTS)"))
        val contactsReady = prep.indexOf("FullResyncPreparation.ready(applicationContext, prepared, FullResyncRecord.TYPE_CONTACTS)")
        assertTrue(prep, contactsReady > contactsMark && contactsReady < prep.indexOf("ContentResolver.requestSync(abAccount, SyncConstants.AUTHORITY_CONTACTS, contactBundle)"))
        val stamp = prep.indexOf("stampResyncEvents(account, calIds, prepared.recordOf(FullResyncRecord.TYPE_CALENDAR))")
        val changing = prep.indexOf("prepared.changing(FullResyncRecord.TYPE_CALENDAR)")
        val mappings = prep.indexOf("syncDatabase.calendarSyncDao().deleteAllByAccount(account.name)")
        val mark = prep.indexOf("put(android.provider.CalendarContract.Events.DIRTY, 1)")
        val ready = prep.indexOf("FullResyncPreparation.ready(applicationContext, prepared, FullResyncRecord.TYPE_CALENDAR)")
        val request = prep.indexOf("ContentResolver.requestSync(account, android.provider.CalendarContract.AUTHORITY, calBundle)")
        assertTrue(prep, open < stamp && stamp < changing && changing < mappings && mappings < mark && mark < ready && ready < request)
        assertTrue(prep, prep.indexOf("FullResyncPreparation.failed(applicationContext, prepared)") > prep.indexOf("} catch (e: Exception) {"))
        val stamping = body(activity, "private fun stampResyncEvents(")
        assertTrue(stamping, stamping.contains("ResyncFingerprint.stampAll(contentResolver, account, calIds, record.id)"))
        // The stamps are the sync adapter's, one batch at a time, and a failed batch throws.
        val all = squash(code(source("calendar/ResyncFingerprint.kt")))
        assertTrue(all.contains("SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, s.id), account)"))
        assertTrue(all.contains("stamped += resolver.applyBatch(CalendarContract.AUTHORITY, ops).sumOf { it.count ?: 0 }"))
        assertFalse("a failed read or write is never swallowed", body(source("calendar/ResyncFingerprint.kt"), "fun stampAll(").contains("catch"))
    }

    @Test
    fun `the download stamps again what it writes into a row still as prepared`() {
        val write = body(calendar, "private fun writeFetchedEventRows(")
        // A dirty row, and since round 9 a deleted one's, whose deletion is the re-sync's too.
        val before = write.indexOf(
            "val resyncRestamp = if ((preserveLocalDirty || deletedRow) && effectiveExistingId != null) { " +
                "resyncRecordToRestamp(provider, account, effectiveExistingId) } else null"
        )
        val batch = write.indexOf("val results = applyToRow(provider, ops, effectiveExistingId)")
        val after = write.indexOf("if (resyncRestamp != null) restampAfterDownload(provider, account, androidEventId, resyncRestamp, event.id)")
        assertTrue(write, before in 0 until batch && after > batch)
        val check = body(calendar, "private fun resyncRecordToRestamp(")
        assertTrue(check, check.contains("?.takeIf { it.localToRemote }"))
        assertTrue(check, check.contains("ResyncFingerprint.stillAsStamped(provider, rowId, it)"))
    }

    @Test
    fun `the calendar upload takes its rules from the record, row by row, and from no run's trigger`() {
        val rows = body(calendar, "private suspend fun uploadDirtyRows(")
        assertFalse(rows, rows.contains("ManualForce") || rows.contains("triggerType"))
        val read = rows.indexOf("val resync = FullResyncRuns.open(context, account.name, FullResyncRecord.TYPE_CALENDAR, TAG)")
        val settle = rows.indexOf("if (resync != null && resync.remoteToLocal && !settleResyncDownloads(account, provider, syncResult, resync)) return")
        val dirty = rows.indexOf("val dirtyRows = readDirtyRows(")
        val decide = rows.indexOf("val resyncRows = resyncUploadRows(account, provider, syncResult, resync, dirtyRows) ?: return")
        assertTrue(rows, read >= 0 && read < settle && settle < dirty && dirty < decide)
        // The start's decision alone never sends a row without emails: each row is asked again right before it goes up
        // (B-092 review F1), a deletion here, a change inside its event's lock (below).
        assertFalse(rows, rows.contains("suppressAttendeeEmails = row.androidEventId in resyncRows"))
        val ask = rows.indexOf("val noEmails = { resyncNoEmails(account, provider, resync, resyncRows, row, syncResult) }")
        val deletion = rows.indexOf("noEmails()?.let { quiet -> uploadDeletedRow(")
        assertTrue(rows, ask > decide && deletion > ask)
        assertTrue(rows, rows.indexOf("suppressAttendeeEmails = quiet,", deletion) in deletion until rows.indexOf("uploadModifiedRow(", deletion))
        assertTrue(rows, rows.indexOf("noEmails = noEmails,") > rows.indexOf("uploadModifiedRow(", deletion))
        // Queued cancellations are no part of a re-sync: retried in every run.
        assertTrue(rows, rows.contains("retryPendingCancellations(account, provider) }") || rows.trim().endsWith("retryPendingCancellations(account, provider)"))
        assertFalse(rows, rows.contains("if (!suppressAttendeeEmails) retryPendingCancellations"))
        // The start-of-run dirty rows are read before the run's download, only while a Remote to Local record is open, and
        // the settle reads them.
        val start = body(calendar, "private fun doPerformSync(")
        assertTrue(start, start.indexOf("resyncDirtyAtStart = readResyncDirtyAtStart(account, provider)") in 0 until start.indexOf("performCalendarSync(account, provider, syncResult, triggerType)"))
        assertTrue(body(calendar, "private fun readResyncDirtyAtStart(").contains("?.takeIf { it.remoteToLocal }"))
        assertTrue(body(calendar, "private suspend fun settleResyncDownloads(").contains("context.packageName, resyncDirtyAtStart, TAG)"))
        // A failure to read what the record has to judge fails the run and uploads nothing.
        val fail = body(calendar, "private fun failResyncUpload(")
        assertTrue(fail, fail.contains("synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }"))
        assertTrue(fail, fail.contains("SyncUtils.recordSwallowedFailure(\"calendar\", account.name, FullResyncCalendar.UNREADABLE_REASON, e)"))
    }

    @Test
    fun `a changed row is asked again inside its event's lock, right before it goes up`() {
        // B-092 review F1: another upload of the same series can hold the lock for as long as its request takes, so the
        // check comes after the wait, and the EXDATE set is collected after the check.
        val row = body(calendar, "private suspend fun uploadModifiedRow(")
        assertTrue(row, row.contains("noEmails: () -> Boolean?,"))
        val parentLock = row.indexOf("parentExdateLocks.computeIfAbsent(parentId) { Mutex() }.withLock {")
        val parentAsk = row.indexOf("?: noEmails()?.let { quiet -> uploadCancelledOccurrenceParent( account, provider, parentId, row.androidCalId, syncResult, uploadContext, quiet ).also { parentExdateOutcomes[parentId] = it } } ?: UploadOutcome.RETRY")
        assertTrue(row, parentLock >= 0 && parentAsk > parentLock)
        // The event's own row goes up in uploadOwnRow (the upload refusals' split, merged into 2.2.10), with the check
        // passed on, and asked there in the same order: the lock, the check, the EXDATE set, the upload. An outcome a
        // deleted occurrence's row stored for the event is reused first, with no check and no set (review finding R2-M1 of
        // the round-2 merge): the set read after that occurrence was shown again came back empty and sent the series a
        // second time, and a check that could not be read failed the run for a row already sent.
        assertTrue(row, row.indexOf("uploadOwnRow(account, provider, row, uploadContext, parentExdateLocks, parentExdateOutcomes, noEmails, syncResult)") > parentAsk)
        val own = body(calendar, "private suspend fun uploadOwnRow(")
        assertTrue(own, own.contains("noEmails: () -> Boolean?,"))
        val ownLock = own.indexOf("parentExdateLocks.computeIfAbsent(row.androidEventId) { Mutex() }.withLock {")
        val reuse = own.indexOf("parentExdateOutcomes[row.androidEventId]?.also {", ownLock)
        val ownAsk = own.indexOf("} ?: noEmails()?.let { quiet ->", ownLock)
        val exdates = own.indexOf("val (ownExdates, ownExdateTz) = collectCancelledExdates(provider, row.androidEventId)")
        val upload = own.indexOf("uploadModifiedEvent( account, provider, row.androidEventId, row.androidCalId, syncResult, uploadContext, quiet,")
        assertTrue(own, ownLock >= 0 && reuse > ownLock && ownAsk > reuse && exdates > ownAsk && upload > exdates)
        assertEquals(own, 1, Regex(Regex.escape("noEmails()")).findAll(own).count())
        assertEquals(own, 1, Regex(Regex.escape("collectCancelledExdates(")).findAll(own).count())
        // The check reads the rows again; a failure to read them keeps the row for the next sync and fails the run.
        val ask = body(calendar, "private fun resyncNoEmails(")
        assertTrue(ask, ask.contains("if (record == null || !record.localToRemote || row.androidEventId !in decided) return false"))
        assertTrue(ask, ask.contains("FullResyncCalendar.stillResync(provider, record, row)"))
        assertTrue(ask, ask.contains("synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }"))
        assertTrue(ask, ask.contains("SyncUtils.recordSwallowedFailure(\"calendar\", account.name, FullResyncCalendar.UNREADABLE_ROW_REASON, e) null"))
        // The EXDATE update the re-sync sent writes its dates back into the series: stamped again, so this app's own write
        // does not read as a change made since the press when the series' own row is asked.
        val parent = body(calendar, "private suspend fun uploadCancelledOccurrenceParent(")
        val before = parent.indexOf("val resyncRestamp = if (suppressAttendeeEmails) resyncRecordToRestamp(provider, account, parentId) else null")
        val write = parent.indexOf("if (writeParentExdates(provider, account, parentId, exdates)) {")
        val after = parent.indexOf("if (resyncRestamp != null) restampOwnWrite(provider, account, parentId, resyncRestamp, \"its cancelled dates written back into it\")")
        assertTrue(parent, before >= 0 && write > before && after > write)
        val back = body(calendar, "private fun writeParentExdates(")
        assertTrue(back, back.contains("mapOf(CalendarContract.Events.EXDATE to all.joinToString(\",\"))"))
        val again = body(calendar, "private fun restampOwnWrite(")
        assertTrue(again, again.contains("ResyncFingerprint.restamp(provider, account, rowId, recordId)"))
    }

    @Test
    fun `a clean calendar run ends a Local to Remote record only once no row it prepared that its upload took still waits`() {
        // Review findings R2-RECORD-END and RV-1 of the round-2 merge: the calendar's run hands the record's end its count of
        // the prepared rows its upload took that still wait, read after the run, and a failure to read them keeps the record.
        val start = body(calendar, "private fun doPerformSync(")
        assertTrue(start, start.contains("resyncRecordId = resyncAtStart, " +
            // Not while a calendar waits for its key, whose rows no upload took (2.2.12).
            "resyncPreparedLeft = { record -> if (notes.attention == null) resyncPreparedLeft(account, provider, record) else null },"))
        // Every run starts with no rows taken, so one whose upload read none hands none on from an earlier run.
        val cleared = start.indexOf("uploadTookOfRun.remove(account.name)")
        assertTrue(start, cleared >= 0 && cleared < start.indexOf("performCalendarSync(account, provider, syncResult, triggerType)"))
        val left = body(calendar, "private fun resyncPreparedLeft(")
        assertTrue(left, left.contains("FullResyncCalendar.preparedLeft(provider, account, record, uploadTookOfRun.remove(account.name)) } catch (e: Exception) {"))
        assertTrue(left, left.trimEnd().endsWith("null"))
        // The rows the upload took are kept where it judges the re-sync's rows, before any early return: readDirtyRows has
        // held back those a collision or a new event in a shared calendar waits on, and uploadTook leaves out those of an
        // event the deletion rules keep on the phone. The upload's suspend function does not grow for it.
        val judged = body(calendar, "private fun resyncUploadRows(")
        val took = judged.indexOf(
            "if (record?.localToRemote == true) { uploadTookOfRun[account.name] = FullResyncCalendar.uploadTook( " +
                "dirtyRows, RemoteDeletionGuard.unappliedIds(context, RemoteDeletionGuard.TYPE_CALENDAR, account.name) ) }"
        )
        assertTrue(judged, took >= 0 && took < judged.indexOf("if (record == null || !record.localToRemote || dirtyRows.isEmpty()) return emptySet()"))
        assertFalse(body(calendar, "private suspend fun uploadDirtyRows(").contains("uploadTookOfRun"))
        assertEquals("declared, cleared, kept, held, read; nowhere else", 5, Regex(Regex.escape("uploadTookOfRun")).findAll(squash(code(calendar))).count())
        // Review finding F1 of round 7: the rows the upload then holds for the answer to their series' collision prompt are
        // taken out of it, read only while a Local to Remote record is open (a set the parallel uploads write: uploadTook's).
        val held = body(calendar, "private inline fun heldForAnswer(")
        assertTrue(held, held.contains("val took = uploadTookOfRun[account.name] ?: return rowIds()?.let { took.removeAll(it.toSet()) }"))
        assertTrue(calendar.contains("private val uploadTookOfRun = java.util.concurrent.ConcurrentHashMap<String, MutableSet<Long>>()"))
        val tookSet = body(source("calendar/FullResyncCalendar.kt"), "fun uploadTook(")
        assertTrue(tookSet, tookSet.contains(".mapTo(java.util.concurrent.ConcurrentHashMap.newKeySet()) { it.androidEventId }"))
        // Held where the hold is decided: a series' cancelled occurrences waiting for the upload, before the RETRY they all
        // read; a single edit whose deletion asks for the series' update, when that is what it waits for.
        val gate = body(calendar, "private fun beforeParentUpload(")
        val heldSeries = gate.indexOf("heldForAnswer(account) { waitingOccurrences(provider, parentId) }")
        assertTrue(body(calendar, "private fun waitingOccurrences(").contains("GuestExclusions.readPending(provider, parentId)?.map { it.id }"))
        assertTrue(gate, heldSeries > gate.indexOf("if (EventConflictGuard.isHeld(context, account.name, protonId)) {") &&
            heldSeries < gate.indexOf("return UploadOutcome.RETRY"))
        val now = body(calendar, "private fun singleEditDeletesNow(")
        assertTrue(now, now.contains("if (CancelledSingleEdits.waitsForAnswer(uploadContext != null, seriesOrganized, seriesHeld)) { heldForAnswer(account) { listOf(row.androidEventId) } }"))
        // And since round 11's review an event the upload itself asks about, with its deleted occurrences.
        assertTrue(body(calendar, "private fun meetsNewerCopy(").contains(
            "heldForAnswer(account) { listOf(rowId) + waitingOccurrences(provider, rowId).orEmpty() }"
        ))
        assertEquals("only those three", 3, Regex(Regex.escape("heldForAnswer(account) {")).findAll(squash(code(calendar))).count())
        // The rows the upload reads (dirty, or deleted) that it took, still as stamped for that record.
        val calendarSide = body(source("calendar/FullResyncCalendar.kt"), "fun preparedLeft(")
        assertTrue(calendarSide, calendarSide.contains("if (!record.localToRemote || took?.isEmpty() == true) return 0"))
        assertTrue(calendarSide, calendarSide.contains("\"(\${CalendarContract.Events.DIRTY} = 1 OR \${CalendarContract.Events.DELETED} = 1) AND \${inCalendars(calIds)}\""))
        assertTrue(calendarSide, calendarSide.contains(".filter { FullResyncRecord.stampOf(it.stamp)?.first == record.id && (took == null || it.id in took) }"))
        assertTrue(calendarSide, calendarSide.contains("FullResyncRules.preparedLeft(record, stamped.map { FullResyncRules.RowNow(it.id, it.stamp, prints[it.id]) }, took)"))
        assertFalse("a failure to read is the caller's, which keeps the record", calendarSide.contains("catch"))
        // The debug verb's count has no run behind it: every row.
        val debug = squash(code(source("settings/ResyncRecordDebug.kt")))
        assertTrue(debug, debug.contains("val left = FullResyncCalendar.preparedLeft(provider, account, r, took = null)"))
        // The end passes the count on; only the calendar's run hands one over.
        val runs = body(source("FullResyncRuns.kt"), "fun endAfterCleanRun(")
        assertTrue(runs, runs.contains("FullResyncRecord.endAfterCleanRun(prefs(context), accountName, type, seenAtStart, runStartedMs, preparedLeft) ?: return"))
        assertFalse("the line no longer says a held row waits", runs.contains("held for an answer"))
        assertFalse("the contacts' run hands no count", squash(code(contacts)).contains("resyncPreparedLeft"))
    }

    @Test
    fun `Keep mine takes an open Local to Remote record's stamps off the event's rows, off the main thread, before the answer`() {
        // Round 9 (an open point of round 7): the answer is the user's own, given after the press, so the phone's version
        // goes up as in any sync, with its emails, as Move and Publish release a held new event (review finding RV-1 of the
        // round-2 merge). Kept, the stamps sent it as the re-sync's, with no email, whenever the record stayed open for
        // another reason (a row Proton keeps refusing, failed runs).
        val receiverSource = source("calendar/EventConflictReceiver.kt")
        val receive = body(receiverSource, "override fun onReceive(")
        // Off the main thread: goAsync, null when the debug verb event-conflict calls onReceive itself.
        val async = receive.indexOf("val pending: PendingResult? = goAsync()")
        val launched = receive.indexOf("CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {")
        val answered = receive.indexOf("if (answer(app, action, accountName, protonEventId, androidEventId)) requestSync(app, accountName)")
        val cancelled = receive.indexOf("app.getSystemService(NotificationManager::class.java)?.cancel(nId)")
        assertTrue(receive, async >= 0 && launched > async && answered > launched && cancelled > answered)
        assertTrue(receive, receive.contains("} finally { pending?.finish() }"))
        assertTrue(receive, receive.contains("val action = intent.action?.takeIf { it == ACTION_KEEP_REMOTE || it == ACTION_KEEP_LOCAL } ?: return"))
        // Keep mine: the stamps first, while the hold still keeps every upload off the event; then the answer is stored, and
        // the hold goes last ([answer] releases it for either answer).
        val keepMine = body(receiverSource, "private fun keepMine(")
        val release = keepMine.indexOf("if (androidEventId > 0) releaseFromResync(context, accountName, protonEventId, androidEventId)")
        val marked = keepMine.indexOf("EventConflictGuard.markLocalWins(context, accountName, protonEventId)")
        assertTrue(keepMine, release >= 0 && marked > release)
        assertFalse(keepMine, keepMine.contains("EventConflictGuard.release("))
        val keepProtons = body(receiverSource, "private fun keepProtons(")
        assertTrue(keepProtons, keepProtons.contains("clearDirty(context, accountName, protonEventId, androidEventId)"))
        assertFalse("Keep Proton's sends nothing of the row, so it takes no stamp off", keepProtons.contains("releaseFromResync"))
        // Only under an open Local to Remote record; the rows still as it stamped them, unstamped in one batch as the sync
        // adapter; any failure, a provider that is not there or not permitted included (review finding R9CAL-REV-7), is
        // logged, and the caller goes on to store the answer.
        val unstamp = body(receiverSource, "private fun releaseFromResync(")
        val record = unstamp.indexOf("val record = FullResyncRuns.open(context, accountName, FullResyncRecord.TYPE_CALENDAR, TAG)?.takeIf { it.localToRemote } ?: return")
        val tried = unstamp.indexOf("try { client = context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY) ?: throw IllegalStateException(\"no calendar provider\")")
        val rows = unstamp.indexOf("val rows = FullResyncCalendar.keepMineRows(client, androidEventId)")
        val released = unstamp.indexOf("val released = FullResyncCalendar.release(client, Account(accountName, ProtonSyncApp.ACCOUNT_TYPE), record, rows)")
        assertTrue(unstamp, record >= 0 && tried > record && rows > tried && released > rows)
        assertTrue(unstamp, unstamp.contains("} catch (e: Exception) { SyncLog.w("))
        assertTrue(unstamp, unstamp.contains("} finally { client?.close() }"))
        assertEquals("the provider is asked for inside the try alone", 1, Regex("acquireContentProviderClient").findAll(unstamp).count())
        // The rows: the event's own and, for a series, the rows its update carries, as asked right before it goes up.
        val calendarSide = source("calendar/FullResyncCalendar.kt")
        val rowsOf = body(calendarSide, "fun keepMineRows(")
        assertTrue(rowsOf, rowsOf.contains("val (selection, args) = seriesRowsQuery(androidEventId)"))
        assertTrue(rowsOf, rowsOf.contains("val ids = LinkedHashSet<Long>().apply { add(androidEventId) }"))
        assertTrue(rowsOf, rowsOf.contains("?: throw IllegalStateException(\"no cursor for the event's rows\")"))
        assertTrue(rowsOf, rowsOf.trimEnd().endsWith("return ids"))
        val still = body(calendarSide, "fun stillResync(")
        assertTrue(still, still.contains("val (selection, args) = seriesRowsQuery(series)"))
        val off = body(calendarSide, "fun release(")
        assertTrue(off, off.contains("val released = stillPrepared(provider, record, ids)"))
        assertTrue(off, off.contains("if (released.isNotEmpty()) provider.applyBatch(ResyncFingerprint.unstampOps(account, released))"))
        assertFalse("a failure is the caller's", off.contains("catch"))
    }

    @Test
    fun `a collision answer is applied one at a time, and only while the event is still held`() {
        // Review finding R9CAL-REV-6: off the main thread two taps ran at once, and an answer applied whatever the event's
        // state, so "Keep Proton's", then "Keep mine" dropped the edit and still left the marker for the next collision.
        val receiverSource = source("calendar/EventConflictReceiver.kt")
        val answer = body(receiverSource, "private fun answer(")
        val locked = answer.indexOf("synchronized(ANSWERS) {")
        val asked = answer.indexOf("if (!EventConflictGuard.isHeld(context, accountName, protonEventId)) {")
        val none = answer.indexOf("return false }")
        val applied = answer.indexOf(
            "keepProtons(context, accountName, protonEventId, androidEventId) " +
                "} else keepMine(context, accountName, protonEventId, androidEventId) " +
                "EventConflictGuard.release(context, accountName, protonEventId) } return true"
        )
        assertTrue(answer, locked >= 0 && asked > locked && none > asked && applied > none)
        assertTrue("an answer that changes nothing says so", answer.substring(asked, none).contains("nothing is waiting for an answer any more"))
        // One lock for the process: every tap gets a receiver object of its own.
        val companion = squash(code(receiverSource.substringAfter("companion object {")))
        assertTrue(companion, companion.contains("private val ANSWERS = Any()"))
        // The prompt goes either way, a sync is asked for only when the answer was applied (above: onReceive).
        assertEquals("one place applies an answer", 1, Regex(Regex.escape("EventConflictGuard.release(")).findAll(code(receiverSource)).count())
    }

    @Test
    fun `an answer given while a Local to Remote preparation runs is carried out right after its stamps and its mark`() {
        // Review finding R9CAL-REV-5: the record is open from the start of the preparation, its stamps come later (after the
        // contacts and the lengths) and its DIRTY mark last. "Keep mine", Move or Publish before the stamps found none to
        // take off, and the stamp written afterwards sent the event as the re-sync's; "Keep Proton's" before the mark cleared
        // the row's, and the bulk mark made the dropped edit a collision again.
        val prep = body(activity, "private fun performFullResyncLocalToRemote(")
        val stamped = prep.indexOf("stampResyncEvents(account, calIds, prepared.recordOf(FullResyncRecord.TYPE_CALENDAR))")
        val released = prep.indexOf("carryOutAnswers(account, prepared.recordOf(FullResyncRecord.TYPE_CALENDAR), afterStamps = true)")
        val mark = prep.indexOf("put(android.provider.CalendarContract.Events.DIRTY, 1)")
        val unmarked = prep.indexOf("carryOutAnswers(account, prepared.recordOf(FullResyncRecord.TYPE_CALENDAR), afterStamps = false)")
        val ready = prep.indexOf("FullResyncPreparation.ready(applicationContext, prepared, FullResyncRecord.TYPE_CALENDAR)")
        assertTrue(prep, stamped >= 0 && released > stamped && mark > released && unmarked > mark && ready > unmarked)
        assertEquals(prep, 2, Regex(Regex.escape("carryOutAnswers(")).findAll(prep).count())
        val carry = body(activity, "private fun carryOutAnswers(")
        assertTrue(carry, carry.contains("val rows = if (afterStamps) FullResyncHold.takeReleased(account.name) else FullResyncHold.takeDropped(account.name)"))
        assertTrue(carry, carry.contains("if (rows.isEmpty()) return"))
        assertTrue(carry, carry.contains(
            "if (afterStamps) FullResyncCalendar.release(it, account, record, rows) else FullResyncCalendar.unmark(it, account, record, rows)"
        ))
        assertTrue("a failure is logged and the preparation goes on", carry.contains("} catch (e: Exception) { SyncLog.w("))
        // The dropped edit's mark only while the row is still as stamped: an edit made after the answer keeps its own.
        val unmark = body(source("calendar/FullResyncCalendar.kt"), "fun unmark(")
        assertTrue(unmark, unmark.contains("for (chunk in stillPrepared(provider, record, ids).chunked(CHUNK)) {"))
        assertTrue(unmark, unmark.contains("SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), ContentValues().apply { put(CalendarContract.Events.DIRTY, 0) }"))
        assertTrue(unmark, unmark.contains("AND \${CalendarContract.Events.DELETED} = 0"))
        // Each answer notes its rows BEFORE it reads or writes what the preparation writes, so whichever of the two comes
        // second finds the other's work: a note after the preparation took its notes comes after its stamps (its mark).
        val receiver = source("calendar/EventConflictReceiver.kt")
        val keepMine = body(receiver, "private fun releaseFromResync(")
        assertTrue(keepMine, keepMine.indexOf("FullResyncHold.noteReleased(accountName, listOf(androidEventId))") in 0 until keepMine.indexOf("FullResyncRuns.open("))
        val keepProtons = body(receiver, "private fun keepProtons(")
        assertTrue(keepProtons, keepProtons.indexOf("FullResyncHold.noteDropped(accountName, androidEventId)") in 0 until
            keepProtons.indexOf("clearDirty(context, accountName, protonEventId, androidEventId)"))
        for ((path, fn) in listOf(
            "calendar/NewEventHoldActions.kt" to "private fun stampedForResync(", "calendar/NewEventHolds.kt" to "private fun releaseMovedSeries("
        )) {
            val text = body(source(path), fn)
            // Read as soon as either says so, the rows noted, and the record read again after the note.
            assertTrue(text, text.contains("if (open() == null && !FullResyncHold.isPreparing(account.name, SyncConstants.AUTHORITY_CALENDAR)) return"))
            val note = text.indexOf("FullResyncHold.noteReleased(account.name, ")
            assertTrue(text, note > text.indexOf("!FullResyncHold.isPreparing(") && text.lastIndexOf("open()") > note)
        }
    }

    @Test
    fun `the cancelled dates the download inserts for a prepared series are stamped for it, and only those`() {
        // B-092 review F2: the purge keeps the prepared (dirty) placeholders, so the download adds a new set; unstamped,
        // where the provider marks them, they turned the whole series ordinary.
        val write = body(calendar, "private fun writeFetchedEventRows(")
        val inserted = write.indexOf("val inserted = provider.applyBatch(exOps)")
        val stamp = write.indexOf("if (resyncRestamp != null) stampResyncPlaceholders(provider, account, inserted, resyncRestamp, event.id)")
        assertTrue(write, inserted >= 0 && stamp > inserted)
        assertTrue(write, write.indexOf("val resyncRestamp = ") < write.indexOf("val results = applyToRow(provider, ops, effectiveExistingId)"))
        val helper = body(calendar, "private fun stampResyncPlaceholders(")
        assertTrue(helper, helper.contains("FullResyncCalendar.stampInserted(provider, account, inserted, recordId)"))
        assertTrue("a failure never stops the download's write", helper.contains("} catch (e: Exception) {"))
        val calendarSide = squash(code(source("calendar/FullResyncCalendar.kt")))
        assertTrue(calendarSide, calendarSide.contains("val ids = insertedIds(inserted.map { it.uri?.lastPathSegment })"))
        assertTrue(calendarSide, calendarSide.contains("val stamped = ResyncFingerprint.stampRows(provider, account, ids, recordId)"))
        // The download's other write into a prepared row: a new occurrence given its series' restored fields (B-113).
        val refill = body(calendar, "private fun refillCopiedOccurrences(")
        val check = refill.indexOf("val resyncRestamp = resyncRecordToRestamp(provider, account, rowId)")
        val update = refill.indexOf("provider.update(", check)
        val again = refill.indexOf("if (resyncRestamp != null) restampOwnWrite(provider, account, rowId, resyncRestamp, \"its series' restored fields written into it\")")
        assertTrue(refill, check >= 0 && update > check && again > update)
    }

    @Test
    fun `the settle line counts the writers by name only with Verbose logging`() {
        // B-117 review F8: the line named the apps that wrote the rows without Verbose logging, against LogNames;
        // writersKey says "this app" or "another app" unless it is on (LocalEventOriginTest holds its text).
        val settle = body(source("calendar/FullResyncCalendar.kt"), "fun settle(")
        assertTrue(settle, settle.contains("writers.merge(LocalEventOrigin.writersKey(row.mutators, ownPackage), 1, Int::plus)"))
        assertFalse(settle, settle.contains("LocalEventOrigin.writers("))
        assertFalse(settle, settle.contains("row.mutators ?:"))
    }

    @Test
    fun `the contacts sync settles only under a Remote to Local record, then uploads as in any sync`() {
        val perform = body(contacts, "private suspend fun performContactsSync(")
        assertFalse(perform, perform.contains("ManualForce") || perform.contains("triggerType"))
        val settle = perform.indexOf("settleResyncContacts(account, parentAccountName, provider, written, dirtyRawContactIds)")
        val held = perform.indexOf("if (me.proton.sync.contacts.filter.ContactFilterSession .uploadsUnsafe(context, parentAccountName, contactLabels.fetched) ) {")
        val upload = perform.indexOf("uploadDirtyContacts(account, parentAccountName, provider, syncResult, activeConflictIds + waiting, uploadGroups, filterSession)")
        val dates = perform.indexOf("rewriteBasicFormContactDates(account, parentAccountName, provider, allContacts, activeConflictIds)")
        assertTrue(perform, settle > perform.indexOf("sweepOrphanedLocalContacts(") && settle < held && held < dates && dates < upload)
        assertTrue(perform, perform.indexOf("val written = HashSet<String>()") < perform.indexOf("val synced = applyFetchedContacts("))
        val apply = body(contacts, "private suspend fun applyFetchedContacts(")
        assertTrue(apply, apply.contains("if (step == ContactStep.WRITTEN) { synced++ syncResult.stats.numInserts++ written += contactMeta.id "))
        val glue = body(contacts, "private suspend fun settleResyncContacts(")
        assertTrue(glue, glue.contains("val record = FullResyncRuns.open(context, parentAccountName, FullResyncRecord.TYPE_CONTACTS, TAG) ?: return"))
        assertTrue(glue, glue.contains("if (!record.remoteToLocal) return"))
        assertTrue(glue, glue.contains("FullResyncContacts.settle(provider, account, record, written, dirtyAtStart, TAG) {"))
    }

    @Test
    fun `the forced flag counts only while a record of its type is open`() {
        val scheduling = squash(code(source("SyncScheduling.kt")))
        assertTrue(scheduling.contains("forced = FullResyncRuns.countsAsForced( context, parentAccountName, syncTypeLabel.lowercase(),"))
        val runs = body(source("FullResyncRuns.kt"), "fun countsAsForced(")
        assertTrue(runs, runs.contains("FullResyncRules.countsAsForced(forceFlag, forceFlag && open(context, accountName, type, tag) != null)"))
        // The label lower-cased is the record's type.
        assertEquals(FullResyncRecord.TYPE_CALENDAR, "Calendar".lowercase())
        assertEquals(FullResyncRecord.TYPE_CONTACTS, "Contacts".lowercase())
    }

    @Test
    fun `a full re-sync of everything leaves out what the phone does not let the app read (review finding U1-2)`() {
        fun section(requested: String, contacts: Boolean = true, calendar: Boolean = true, allowed: Boolean = true) =
            FullResyncPreparation.sectionOf(requested, contacts, calendar, contactsAllowed = allowed, calendarAllowed = true)
        // The contacts permission refused at the sign-in, contacts sync still switched on: the whole re-sync stopped at the
        // phone's contact groups, which it could not read, and the calendar was not loaded again. In 2.2.9 it was.
        assertEquals("calendar", section("all", allowed = false))
        assertNull(section("contacts", allowed = false))
        // The calendar's permission the same way round: the contacts were removed for the re-sync, and it stopped at the calendar
        // before it asked for them again (review finding CAL-UPG-4).
        assertEquals("contacts", FullResyncPreparation.sectionOf("all", contactsOn = true, calendarOn = true, contactsAllowed = true, calendarAllowed = false))
        assertNull(FullResyncPreparation.sectionOf("calendar", contactsOn = true, calendarOn = true, contactsAllowed = true, calendarAllowed = false))
        // Everything else as before.
        assertEquals("all", section("all"))
        assertEquals("contacts", section("contacts"))
        assertEquals("calendar", section("calendar", allowed = false))
        assertEquals("contacts", section("all", calendar = false))
        assertEquals("calendar", section("all", contacts = false))
        assertNull(section("calendar", calendar = false))
        // The settings screen asks for both permissions of each, for either direction.
        val screen = body(activity, "private fun sectionsStillEnabled(")
        assertTrue(screen, screen.contains("val contactsAllowed = allowed(android.Manifest.permission.READ_CONTACTS, android.Manifest.permission.WRITE_CONTACTS)"))
        assertTrue(screen, screen.contains("val calendarAllowed = allowed(android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.WRITE_CALENDAR)"))
        assertTrue(screen, screen.contains("FullResyncPreparation.sectionOf(section, contactsOn, calendarOn, contactsAllowed, calendarAllowed)"))
    }

    @Test
    fun `a backup restored over the account of its name opens the same record before its wipe`() {
        val import = source("backup/ImportManager.kt")
        val apply = body(import, "suspend fun apply(")
        assertTrue(apply, apply.contains("overwriteInPlace(context, sessionManager, keyManager, syncDatabase, session, acct, match)"))
        assertFalse("the other branch (a new account, or one under another name) opens none", apply.contains("FullResyncPreparation"))
        val over = body(import, "private suspend fun overwriteInPlace(")
        assertTrue(over, over.contains("val prepared = FullResyncPreparation.Prepared(match.name, SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL)"))
        val open = over.indexOf("FullResyncPreparation.open(")
        assertTrue(over, open >= 0 && over.contains("\"all\", groupsRequired = false )"))
        assertTrue(over, open < over.indexOf("wipeLocalAccountData(context, syncDatabase, acct.displayName)"))
        assertTrue(over, over.indexOf("} finally { FullResyncPreparation.readyAll(context, prepared) ") > over.indexOf("AccountProvisioner.provision("))
        // And the replaced session's keys, once the new session is stored, however the restore ended (2.2.10, B-120 review),
        // then the one-time re-sign's marks once more (review finding R7-ACC-REV-2, ContactCardResignPassTest).
        assertTrue(over, over.endsWith(
            "} finally { FullResyncPreparation.readyAll(context, prepared) me.proton.sync.SyncUtils.forgetKeys(keyManager, acct.displayName) " +
                "me.proton.sync.contacts.ContactCardResignPass.State.forget( PreferenceManager.getDefaultSharedPreferences(context), acct.displayName ) }"
        ))
        // Its wipe takes the rows that came from Proton by the Remote to Local wipe's own rule, Proton ids without a
        // mapping included, so the download never adopts a kept tombstone and sends its deletion.
        val wipe = body(import, "private suspend fun wipeLocalAccountData(")
        assertTrue(wipe, wipe.contains("if (me.proton.sync.calendar.PhoneOnlyRows.isFromProton(id, ec.getString(1), ec.getString(2), protonEventIds)) ids.add(id)"))
        assertTrue(wipe, wipe.contains("arrayOf(CalendarContract.Events._ID, CalendarContract.Events._SYNC_ID, CalendarContract.Events.ORIGINAL_SYNC_ID)"))
    }

    @Test
    fun `the resync-record verb reaches its helper`() {
        val debug = squash(code(activity))
        assertTrue(debug.contains("\"resync_record\" -> ResyncRecordDebug.run(applicationContext, account, section, intent, lifecycleScope)"))
        val script = File("../tools/debug/sync-debug.sh")
        org.junit.Assume.assumeTrue("no debug script in this source tree", script.exists())
        val text = script.readText()
        assertTrue(text.contains("  resync-record)\n"))
        assertTrue(text.contains("--es debug_command resync_record --es account \"\$(dq \"\$2\")\" --es section \"\$section\" --es mode \"\$3\" \"\${extra[@]}\""))
    }
}
