package me.proton.sync.calendar

import me.proton.sync.R
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncUtils
import me.proton.sync.api.models.CalendarSettingsData
import me.proton.sync.api.models.EventNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.UnknownHostException

/**
 * A calendar's default reminders that could not be read are unknown, not empty (DefaultReminders, B-012, 2.2.10): the
 * upload holds the calendar's new and changed events, the download leaves a new or changed event that inherits them as it
 * is, its mapping untouched, and keeps the cursor unsaved. Made-up accounts and calendar ids only.
 */
class DefaultRemindersTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val MAPPER = "src/main/java/me/proton/sync/calendar/CalendarMapper.kt"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(source: String, signature: String): String {
        assertTrue("$signature not found", source.contains(signature))
        return source.substringAfter(signature).substringBefore("\n    }\n")
    }

    private val defaults = CalendarSettingsData(
        defaultPartDayNotifications = listOf(EventNotification(type = 1, trigger = "-PT15M")),
        defaultFullDayNotifications = listOf(EventNotification(type = 1, trigger = "PT12H"))
    )

    @Test
    fun `a failed read holds the upload, a read one does not, an empty one included`() {
        assertTrue(DefaultReminders.holdsUpload(CalendarSettingsRead(null, httpCode = 503)))
        assertTrue(DefaultReminders.holdsUpload(CalendarSettingsRead(null, cause = UnknownHostException("made-up"))))
        assertTrue(DefaultReminders.holdsUpload(null))
        assertFalse(DefaultReminders.holdsUpload(CalendarSettingsRead(defaults)))
        // A calendar without default reminders is known to have none: its events go up as before.
        assertFalse(DefaultReminders.holdsUpload(CalendarSettingsRead(CalendarSettingsData())))
        assertFalse(CalendarSettingsRead(null).known)
        assertTrue(CalendarSettingsRead(CalendarSettingsData()).known)
    }

    @Test
    fun `the download leaves only an event that inherits the defaults, and only while they are unknown`() {
        assertTrue(DefaultReminders.leavesEvent(eventNotifications = null, settingsKnown = false))
        assertFalse(DefaultReminders.leavesEvent(eventNotifications = null, settingsKnown = true))
        // An event with its own list, an empty one too, is written as Proton has it.
        assertFalse(DefaultReminders.leavesEvent(emptyList(), settingsKnown = false))
        assertFalse(DefaultReminders.leavesEvent(listOf(EventNotification(type = 0, trigger = "-PT1H")), settingsKnown = false))
        assertTrue(DefaultReminders.retriesDownload(settingsKnown = false))
        assertFalse(DefaultReminders.retriesDownload(settingsKnown = true))
    }

    @Test
    fun `the reason names no calendar and no event, and Proton's status or the network cause picks the text`() {
        assertEquals(
            "The default reminders of one calendar could not be read, so its new and changed events were not uploaded yet: HTTP 503",
            DefaultReminders.uploadHeldReason(503)
        )
        assertEquals(
            "The default reminders of one calendar could not be read, so its new and changed events were not uploaded yet",
            DefaultReminders.uploadHeldReason(null)
        )
        fun shown(reason: String, cause: Throwable?, retries: Boolean): Int {
            SyncUtils.recordSwallowedFailure("calendar", "made-up-b012", reason, cause)
            return SyncNotificationHelper.friendlyMessageRes(SyncUtils.consumeSwallowedFailure("calendar", "made-up-b012")!!, retries)
        }
        assertEquals(R.string.error_server_error, shown(DefaultReminders.uploadHeldReason(503), null, true))
        assertEquals(R.string.error_server_error_tap_sync, shown(DefaultReminders.uploadHeldReason(503), null, false))
        assertEquals(R.string.error_request_rejected, shown(DefaultReminders.uploadHeldReason(422), null, true))
        assertEquals(R.string.error_no_internet, shown(DefaultReminders.uploadHeldReason(null), UnknownHostException("made-up"), true))
        // The download's own reason reads the same way.
        assertEquals(
            "The default reminders of one calendar could not be read, so its new and changed events were not downloaded yet: HTTP 503",
            DefaultReminders.downloadHeldReason(503)
        )
        assertEquals(R.string.error_server_error, shown(DefaultReminders.downloadHeldReason(503), null, true))
        assertEquals(R.string.error_no_internet, shown(DefaultReminders.downloadHeldReason(null), UnknownHostException("made-up"), true))
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `a failed read is kept as unknown, never as a calendar without defaults`() {
        val read = squash(code(body(adapter, "private suspend fun readCalendarSettings(")))
        assertTrue(read, read.contains("CalendarSettingsRead(null, httpCode = response.code())"))
        assertTrue(read, read.contains("CalendarSettingsRead(null, cause = e)"))
        assertFalse(read, read.contains("CalendarSettingsData("))
        assertFalse(adapter.contains("fun fetchCalendarSettings("))
        // The download reads it the same way, and the upload context keeps the whole read.
        val sync = squash(code(body(adapter, "private suspend fun syncCalendarEvents(")))
        assertTrue(sync, sync.contains("val settingsRead = readCalendarSettings(account.name, calInfo.id)"))
        assertTrue(sync, sync.contains("settingsRead = settingsRead,"))
        val apply = squash(code(adapter.substringAfter("private class EventApplyContext(").substringBefore("\n    }\n")))
        assertTrue(apply, apply.contains("val calendarSettings: CalendarSettingsData? get() = settingsRead.settings"))
        val context = squash(code(body(adapter, "private suspend fun prepareCalendarUploadContext(")))
        assertTrue(context, context.contains("settingsRead = readCalendarSettings(account.name, protonCalendarId),"))
    }

    @Test
    fun `the upload holds a calendar's creates and updates while its defaults are unknown, counted once a run`() {
        val modified = squash(code(body(adapter, "private suspend fun uploadModifiedEvent(")))
        val hold = modified.indexOf("uploadHold(account, uploadContext, existingMapping, seriesMapping, androidEventId, syncResult)?.let { return it }")
        assertTrue(modified, hold >= 0 && hold < modified.indexOf("val parts = buildIcalParts("))
        val gate = squash(code(body(adapter, "private fun uploadHold(")))
        assertTrue(gate, gate.contains(
            "if (DefaultReminders.holdsUpload(settings)) { if (uploadContext.settingsHoldCounted.compareAndSet(false, true)) { " +
                "synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ } SyncUtils.recordSwallowedFailure( " +
                "\"calendar\", account.name, DefaultReminders.uploadHeldReason(settings.httpCode), settings.cause ) }"
        ))
        assertTrue(gate, gate.contains("return UploadOutcome.RETRY } return null"))
        assertFalse(adapter.contains("suspend fun uploadHold("))
        // Deletions never come through it: they carry no reminders.
        assertFalse(squash(code(body(adapter, "private suspend fun uploadDeletedRow("))).contains("uploadHold("))
    }

    @Test
    fun `the download leaves an inheriting event untouched and the calendar's cursor unsaved while its defaults are unknown`() {
        val apply = squash(code(body(adapter, "private suspend fun applyFetchedEvents(")))
        // After the collision guard, for an event it lets through as it is: a row with an unsent edit keeps its own rows.
        val leave = apply.indexOf(
            "if (collision == LocalCollision.APPLY_SERVER && leavesForUnknownDefaults(account, event, ctx, syncResult)) continue"
        )
        assertTrue(apply, leave > apply.indexOf("if (collision == LocalCollision.PRESERVE_LOCAL_DIRTY) preserveLocalDirty = true"))
        // Before anything of it is written or recorded: its mapping stays as it was, so the next download applies it whole.
        assertTrue(apply, leave < apply.indexOf("val androidEventId = writeFetchedEventRows("))
        assertTrue(apply, leave < apply.indexOf("calendarEventSyncDao.upsert( buildFetchedMapping("))
        val leaves = squash(code(body(adapter, "private fun leavesForUnknownDefaults(")))
        assertTrue(leaves, leaves.contains("if (!DefaultReminders.leavesEvent(event.notifications, read.known)) return false"))
        assertTrue(leaves, leaves.contains(
            "ctx.retryCalendar.set(true) if (ctx.defaultsHoldCounted.compareAndSet(false, true)) { " +
                "synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ } " +
                "SyncUtils.recordSwallowedFailure(\"calendar\", account.name, DefaultReminders.downloadHeldReason(read.httpCode), read.cause) }"
        ))
        assertFalse(adapter.contains("suspend fun leavesForUnknownDefaults("))
        // No partial write any more: the mapper and the row writer know nothing of unknown defaults.
        assertFalse(File(MAPPER).readText().contains("keepReminderRows"))
        assertFalse(squash(code(body(adapter, "private fun writeFetchedEventRows("))).contains("DefaultReminders"))
        // The cursor stays unsaved, so the next sync lists the calendar again.
        val context = squash(code(adapter.substringAfter("private class EventApplyContext(").substringBefore("\n    }\n")))
        assertTrue(context, context.contains("AtomicBoolean(DefaultReminders.retriesDownload(settingsRead.known))"))
        val sync = squash(code(body(adapter, "private suspend fun syncCalendarEvents(")))
        // With B-017's retryFailed beside it since the 2.2.10 merge.
        assertTrue(sync, sync.contains("val triesAgain = fetchHadFailures || applyCtx.retryUndecryptable.get() || applyCtx.retryCalendar.get() || applyCtx.retryFailed.get() ") && sync.contains("fetch.cursor ?: currentModelEventId, triesAgain,"))
        // The backfill of an unchanged event gives nothing while they are unknown, as before (and since 2.2.10, B-035, none
        // while the mark of reminders cleared on the phone is set).
        val unchanged = squash(code(body(adapter, "private fun finishUnchangedEvent(")))
        assertTrue(unchanged, unchanged.contains(
            "val toBackfill = ClearedReminders.effective( event.notifications, existing.remindersCleared, " +
                "defaultNotificationsFor(calendarSettings, event.fullDay == 1) )"
        ))
        assertNull(ClearedReminders.effective(null, cleared = false, defaults = null))
        // And the windowed listing fetches such an event again: its stored modify time is behind Proton's, or it has no mapping.
        assertTrue(listingSaysChanged(0L, 1_765_000_200L, 1_765_000_000L, 1_765_000_100L))
    }

    @Test
    fun `the debug fixture is read in debug builds only, and its key goes with the account`() {
        val read = squash(code(body(adapter, "private suspend fun readCalendarSettings(")))
        assertTrue(read, read.startsWith(
            "accountName: String, protonCalendarId: String): CalendarSettingsRead { if (me.proton.sync.BuildConfig.DEBUG &&"
        ))
        assertTrue(me.proton.sync.SyncPreferences.ACCOUNT_SCOPED_PREFIXES.contains("debug_calendar_settings_fixture_"))
        assertEquals(
            "debug_calendar_settings_fixture_made-up",
            me.proton.sync.SyncPreferences.debugCalendarSettingsFixtureKey("made-up")
        )
    }
}
