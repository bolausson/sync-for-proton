package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import androidx.preference.PreferenceManager
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.db.daos.CalendarEventSyncDao
import me.proton.sync.db.daos.CalendarSyncDao

/**
 * Test fixtures for what a calendar download writes (2.2.10), reached only from SyncSettingsActivity.handleDebugCommand,
 * which refuses everything in a release build. Each logs under "DebugCommand" and writes only this phone's copy and the
 * app's own records: nothing is sent to Proton, and no sync is requested. Call them off the main thread.
 */
internal object CalendarDownloadDebug {
    private const val TAG = "DebugCommand"

    /**
     * Whether row [eventId] is deleted on this phone, its deletion waiting to go up (DELETED set): the fixtures that move a
     * row refuse it (review finding R7-CALDL-REV-4), as such a row's write takes the start alone and the provider gives
     * the deleted event an occurrence again (EventExpansion.written). False when it cannot be read: the write's own
     * re-check still leaves such a row alone.
     */
    internal fun deletedOnPhone(resolver: android.content.ContentResolver, eventId: Long): Boolean = try {
        resolver.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId), arrayOf(CalendarContract.Events.DELETED),
            null, null, null
        )?.use { c -> c.moveToFirst() && !c.isNull(0) && c.getInt(0) != 0 } == true
    } catch (e: Exception) {
        false
    }

    /**
     * window_fixture (B-013): one synced row moved by [days] on this phone, as the sync adapter (so it stays clean), its
     * baseline taken again, and its stamp set a second before Proton's: as if Proton had moved the event from where the
     * row now is to where it really is. Moved into a Custom range from outside it, the row is what the windowed run's
     * refresh downloads by id (OutOfWindowRefresh), and the download then puts it back at Proton's time. The write carries
     * the row's whole expansion set (EventExpansion, 2.2.10), so its occurrences move with it in every calendar app. Never
     * for a row deleted on this phone whose deletion waits to go up: the start moved alone, as such a row's write takes it,
     * had the provider give the deleted event an occurrence again. A write that changed nothing (the row changed since its
     * read, holds a value the write cannot carry back, or has no start) is logged as not written, and nothing else changes
     * (review finding R7-CALDL-REV-4: through it the fixture re-baselined the row and set its stamp all the same).
     */
    suspend fun windowFixture(context: Context, account: Account, dao: CalendarEventSyncDao, eventId: Long, days: Int) {
        val mapping = dao.getByAndroidId(account.name, eventId)
        if (mapping == null) {
            SyncLog.w(TAG, "window_fixture ignored: row $eventId has no mapping on '${account.name}'")
            return
        }
        val resolver = context.contentResolver
        if (deletedOnPhone(resolver, eventId)) {
            SyncLog.w(TAG, "window_fixture ignored: row $eventId is deleted on this phone, its deletion waiting to go up")
            return
        }
        // An event a calendar app saved in a shape the provider's clean-up leaves without a length gets it as Android keeps
        // it first (SeriesLengths, 2.2.10): the write below is the sync adapter's, which the provider tidies so.
        SeriesLengths.passRows(resolver, account, listOf(eventId)).takeIf { it.eventful }
            ?.let { SyncLog.i(TAG, "window_fixture: row $eventId first: ${it.summary()}") }
        val row = resolver.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
            arrayOf(
                CalendarContract.Events.ACCOUNT_NAME, CalendarContract.Events.ACCOUNT_TYPE,
                CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND
            ),
            null, null, null
        )?.use { c ->
            if (!c.moveToFirst() || c.getString(0) != account.name || c.getString(1) != account.type) null
            else c.getLong(2) to (if (c.isNull(3)) null else c.getLong(3))
        }
        if (row == null) {
            SyncLog.w(TAG, "window_fixture ignored: row $eventId is not one of '${account.name}'s events")
            return
        }
        val shift = days * 86_400_000L
        val client = resolver.acquireContentProviderClient(CalendarContract.AUTHORITY) ?: return
        client.use { provider ->
            // Its start and end moved with the row's whole expansion set (EventExpansion, 2.2.10): the provider expands the
            // row again from this update's own values alone, and DTSTART and DTEND alone made a series one occurrence. A
            // row read deleted gets no change (its write takes the start alone, which gives the deleted event an occurrence
            // again), and the update re-checks DELETED as read (EventExpansion.checkedColumns).
            val written = EventExpansion.update(provider, account, eventId) { set ->
                if (EventExpansion.isDeleted(set)) null else EventExpansion.shifted(set, shift)
            }
            if (written == 0) {
                SyncLog.w(TAG, "window_fixture: row $eventId not written (deleted, changed since its read, holding a value " +
                    "the write cannot carry back, or without a start); nothing else changed")
                return
            }
            val shared = EventConflictGuard.readSharedValues(provider, eventId)
            dao.setBaseline(
                account.name, mapping.protonEventId,
                shared?.let { EventConflictGuard.fingerprintOf(it) }, shared?.let { SyncedTimes.encode(it) }
            )
        }
        val stamp = if (mapping.lastModified > 1) mapping.lastModified - 1 else mapping.lastModified
        dao.getByProtonId(account.name, mapping.protonEventId)?.let { dao.upsert(it.copy(lastModified = stamp)) }
        SyncLog.i(TAG, "window_fixture: row $eventId (event ${mapping.protonEventId}) moved by $days day(s) on this phone and " +
            "re-baselined, its stamp a second before Proton's; next: \"sync ${account.name} calendar\"")
    }

    /**
     * download_fault (B-017). With a row id: from now until off or the app's process ends, every write of that row's event
     * fails as a write the provider refused would ([EventDownloadFailures.debugFailEventId]), and the event is marked to
     * be downloaded again (stamp 0, its calendar's cursor cleared) so the next calendar sync tries it. off ends that;
     * show logs the account's download counts (event ids and how many failures each has met).
     */
    suspend fun downloadFault(
        context: Context,
        account: Account,
        dao: CalendarEventSyncDao,
        calendarDao: CalendarSyncDao,
        mode: String?,
        eventId: Long?
    ) {
        when (mode) {
            "off" -> {
                EventDownloadFailures.debugFailEventId = null
                SyncLog.i(TAG, "download_fault off: event writes are no longer made to fail")
            }
            "show" -> {
                val prefs = PreferenceManager.getDefaultSharedPreferences(context)
                val strikes = EventDownloadFailures.parse(prefs.getString(SyncPreferences.eventDownloadStrikesKey(account.name), null))
                // And the lasting notice (2.2.10): the events it names from the third failure on, what it named when a sync
                // last settled it, and whether it is on screen.
                val givenUp = EventDownloadFailures.givenUp(prefs, account.name)
                val noticed = EventDownloadFailures.noticedIds(prefs, account.name)
                SyncLog.i(TAG, "download_fault show '${account.name}': ${strikes.size} event(s) counted" +
                    strikes.entries.joinToString("") { "; calendar ${it.key.first.take(8)} event ${it.key.second}: ${it.value}" } +
                    " | failing now: ${EventDownloadFailures.debugFailEventId ?: "none"}" +
                    " | notice: ${givenUp.size} given up, ${noticed.size} named at the last settling, " +
                    "shown ${me.proton.sync.SyncNotificationHelper.isEventDownloadsFailedShown(context, account.name)}")
            }
            else -> {
                val mapping = eventId?.let { dao.getByAndroidId(account.name, it) }
                if (mapping == null) {
                    SyncLog.w(TAG, "download_fault ignored: row $eventId has no mapping on '${account.name}'")
                    return
                }
                EventDownloadFailures.debugFailEventId = mapping.protonEventId
                dao.upsert(mapping.copy(lastModified = 0L, cachedModifyTime = null))
                calendarDao.getByProtonId(account.name, mapping.protonCalendarId)?.let {
                    if (it.lastModelEventId != null) calendarDao.upsert(it.copy(lastModelEventId = null))
                }
                SyncLog.i(TAG, "download_fault: every write of event ${mapping.protonEventId} (row $eventId) now fails until " +
                    "\"download-fault ${account.name} off\" or the app's process ends; it is downloaded again by the next " +
                    "calendar sync (\"sync ${account.name} calendar\")")
            }
        }
    }

    /** The made-up text the stale_fixture writes (2.2.10, B-036): never anyone's real text. */
    private const val FIXTURE_TEXT = "Sync fixture B-036"

    /** The columns stale_fixture reads, in this order. */
    private val STALE_COLUMNS = arrayOf(
        CalendarContract.Events.ACCOUNT_NAME, CalendarContract.Events.ACCOUNT_TYPE, CalendarContract.Events.CALENDAR_ID,
        CalendarContract.Events.TITLE, CalendarContract.Events.DESCRIPTION, CalendarContract.Events.EVENT_LOCATION,
        CalendarContract.Events.RRULE, CalendarContract.Events.RDATE, CalendarContract.Events.EXDATE,
        CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND, CalendarContract.Events.DURATION,
        CalendarContract.Events.ALL_DAY, CalendarContract.Events.EVENT_TIMEZONE, CalendarContract.Events.ORIGINAL_SYNC_ID,
        CalendarContract.Events.DIRTY, CalendarContract.Events.DELETED
    )

    /** One row as stale_fixture reads it ([STALE_COLUMNS]): the account's own, or null. */
    private class StaleRow(val calendarId: Long, val text: List<String?>, val values: List<String?>) {
        val rrule get() = values[0]
        val rdate get() = values[1]
        val exdate get() = values[2]
        val dtStart get() = values[3]?.toLongOrNull()
        val dtEnd get() = values[4]?.toLongOrNull()
        val allDay get() = values[6] == "1"
        val timezone get() = values[7]
        val originalSyncId get() = values[8]
        val dirty get() = values[9] == "1"
        val deleted get() = values[10].let { it != null && it != "0" }
        val series get() = !rrule.isNullOrEmpty() || !rdate.isNullOrEmpty()

        /** What the row holds, by character counts and presence only: never its text (no personal data in the log). */
        fun describe(): String {
            fun count(v: String?) = if (v.isNullOrEmpty()) "none" else "${v.length} chars"
            fun set(v: String?) = if (v.isNullOrEmpty()) "none" else "set"
            val exdates = exdate?.split(',')?.count { it.isNotBlank() } ?: 0
            return "title ${count(text[0])}, description ${count(text[1])}, location ${count(text[2])}, rrule ${set(rrule)}, " +
                "rdate ${set(rdate)}, exdate $exdates value(s), dtend ${set(values[4])}, duration ${set(values[5])}, dirty ${values[9]}, " +
                "deleted ${values[10]}"
        }
    }

    private fun readStaleRow(provider: android.content.ContentProviderClient, account: Account, eventId: Long): StaleRow? =
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId), STALE_COLUMNS, null, null, null
        )?.use { c ->
            if (!c.moveToFirst() || c.getString(0) != account.name || c.getString(1) != account.type) return@use null
            val strings = List(STALE_COLUMNS.size) { i -> if (c.isNull(i)) null else c.getString(i) }
            StaleRow(c.getLong(2), strings.subList(3, 6), strings.subList(6, STALE_COLUMNS.size))
        }

    /** The clean cancelled placeholders the download wrote for [protonEventId] (CalendarSyncAdapter.purgeExdatePlaceholders' rows). */
    private fun placeholderCount(provider: android.content.ContentProviderClient, calendarId: Long, protonEventId: String): Int =
        provider.query(
            CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
            "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.ORIGINAL_SYNC_ID} = ? AND " +
                "${CalendarContract.Events.STATUS} = ? AND ${CalendarContract.Events.DIRTY} = 0 AND " +
                "${CalendarContract.Events._SYNC_ID} IS NULL AND ${CalendarContract.Events.DELETED} = 0",
            arrayOf(calendarId.toString(), protonEventId, CalendarContract.Events.STATUS_CANCELED.toString()), null
        )?.use { it.count } ?: 0

    /**
     * stale_fixture (2.2.10; B-036, and the stale exclusions of a series): one synced, clean row of [account] made to hold
     * what Proton's copy may lack, as versions before 2.2.10 left a row after Proton cleared something, then marked for the
     * next calendar sync to download again (the re-time mark, its calendar's cursor cleared). Written as the sync adapter
     * with DIRTY = 0, as the download writes, carrying the row's whole expansion set (EventExpansion, 2.2.10), and
     * re-baselined, so the download's re-time gate re-applies it. [mode] text
     * gives it a made-up title, description and location; exclusion excludes a series' first occurrence, in its EXDATE
     * column and by a cancelled placeholder row as the download writes one; rule makes a single event repeat daily, three
     * times; rdate makes a single event a series of extra dates (its own start, a week and two weeks later), as a calendar
     * app on the phone writes one that no upload sends to Proton (review finding CTS-1: a calendar the phone writes to keeps
     * it, with its exclusions and its length, a subscribed one loses it). The next sync writes Proton's copy over it: what
     * that copy proves gone is emptied (ClearedFields), what Proton holds comes back. show is read-only: which of those
     * columns the row holds (character counts only, never text), its clean placeholders and its mark. Never for a row with
     * an unsent edit or deletion. A write that changed nothing (the row changed since its read, or holds a value the write
     * cannot carry back) is logged as not written, and nothing else changes: no placeholder, no baseline, no mark (review
     * finding R7-CALDL-REV-4). Sends nothing to Proton and requests no sync.
     */
    suspend fun staleFixture(
        context: Context,
        account: Account,
        dao: CalendarEventSyncDao,
        calendarDao: CalendarSyncDao,
        eventId: Long,
        mode: String?
    ) {
        val mapping = dao.getByAndroidId(account.name, eventId)
        if (mapping == null) {
            SyncLog.w(TAG, "stale_fixture ignored: row $eventId has no mapping on '${account.name}'")
            return
        }
        val client = context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY) ?: return
        client.use { provider ->
            val row = readStaleRow(provider, account, eventId)
            if (row == null) {
                SyncLog.w(TAG, "stale_fixture ignored: row $eventId is not one of '${account.name}'s events")
                return
            }
            if (mode == "show") {
                SyncLog.i(TAG, "stale_fixture show: row $eventId (event ${mapping.protonEventId}): ${row.describe()}, " +
                    "${placeholderCount(provider, row.calendarId, mapping.protonEventId)} clean placeholder(s), " +
                    "mark ${mapping.syncTag ?: "none"}")
                return
            }
            // A deletion waiting to go up is an unsent edit too (review finding R7-CALDL-REV-4).
            if (row.dirty || row.deleted) {
                SyncLog.w(TAG, "stale_fixture ignored: row $eventId has an unsent edit or deletion")
                return
            }
            val override = row.originalSyncId != null || mapping.cachedRecurrenceId != null
            val start = row.dtStart
            // The columns this mode writes; an update of the row's expansion set carries the rest of it (EventExpansion, 2.2.10).
            val values = LinkedHashMap<String, Any?>()
            when (mode) {
                "text" -> {
                    values[CalendarContract.Events.TITLE] = "$FIXTURE_TEXT title"
                    values[CalendarContract.Events.DESCRIPTION] = "$FIXTURE_TEXT description"
                    values[CalendarContract.Events.EVENT_LOCATION] = "$FIXTURE_TEXT location"
                }
                "exclusion" -> {
                    if (!row.series || override || start == null) {
                        SyncLog.w(TAG, "stale_fixture exclusion ignored: row $eventId is no series")
                        return
                    }
                    val value = fixtureDateText(start, row.allDay)
                    values[CalendarContract.Events.EXDATE] = row.exdate?.takeIf { it.isNotBlank() }?.let { "$it,$value" } ?: value
                }
                "rule" -> {
                    if (row.series || override || start == null) {
                        SyncLog.w(TAG, "stale_fixture rule ignored: row $eventId is a series or a single edit")
                        return
                    }
                    val seconds = ((row.dtEnd ?: start) - start).coerceAtLeast(0L) / 1000L
                    values[CalendarContract.Events.RRULE] = "FREQ=DAILY;COUNT=3"
                    values[CalendarContract.Events.DURATION] = "P${if (row.allDay) seconds.coerceAtLeast(86_400L) else seconds}S"
                    values[CalendarContract.Events.DTEND] = null
                    values[CalendarContract.Events.EVENT_END_TIMEZONE] = null
                }
                "rdate" -> {
                    if (row.series || override || start == null) {
                        SyncLog.w(TAG, "stale_fixture rdate ignored: row $eventId is a series or a single edit")
                        return
                    }
                    // Its own start first: AOSP adds the start of a series of extra dates only from its RDATE (B-016).
                    val week = 7L * 86_400_000L
                    val seconds = ((row.dtEnd ?: start) - start).coerceAtLeast(0L) / 1000L
                    values[CalendarContract.Events.RDATE] = (listOf(start, start + week, start + 2 * week)
                        .joinToString(",") { fixtureDateText(it, row.allDay) })
                    values[CalendarContract.Events.DURATION] = "P${if (row.allDay) seconds.coerceAtLeast(86_400L) else seconds}S"
                    values[CalendarContract.Events.DTEND] = null
                    values[CalendarContract.Events.EVENT_END_TIMEZONE] = null
                }
                else -> {
                    SyncLog.w(TAG, "stale_fixture ignored: mode must be text, exclusion, rule, rdate or show")
                    return
                }
            }
            values[CalendarContract.Events.DIRTY] = 0
            val eventsUri = SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)
            // Nothing else changes when it wrote nothing (review finding R7-CALDL-REV-4): no placeholder, no baseline, no mark.
            // A row deleted since its read gets no change either.
            if (EventExpansion.update(provider, account, eventId) { set -> if (EventExpansion.isDeleted(set)) null else values } == 0) {
                SyncLog.w(TAG, "stale_fixture $mode: row $eventId not written (deleted or changed since its read, or holding a " +
                    "value the write cannot carry back); nothing else changed")
                return
            }
            if (mode == "exclusion" && start != null) {
                provider.insert(eventsUri, ContentValues().apply {
                    put(CalendarContract.Events.CALENDAR_ID, row.calendarId)
                    put(CalendarContract.Events.ORIGINAL_SYNC_ID, mapping.protonEventId)
                    put(CalendarContract.Events.ORIGINAL_INSTANCE_TIME, start)
                    put(CalendarContract.Events.ORIGINAL_ALL_DAY, if (row.allDay) 1 else 0)
                    put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CANCELED)
                    put(CalendarContract.Events.DTSTART, start)
                    put(CalendarContract.Events.DTEND, start + if (row.allDay) 86_400_000L else 3_600_000L)
                    put(CalendarContract.Events.ALL_DAY, if (row.allDay) 1 else 0)
                    put(CalendarContract.Events.EVENT_TIMEZONE, if (row.allDay) "UTC" else row.timezone ?: "UTC")
                    put(CalendarContract.Events.DIRTY, 0)
                })
            }
            val shared = EventConflictGuard.readSharedValues(provider, eventId)
            dao.setBaseline(
                account.name, mapping.protonEventId,
                shared?.let { EventConflictGuard.fingerprintOf(it) }, shared?.let { SyncedTimes.encode(it) }
            )
        }
        dao.setSyncTag(account.name, listOf(mapping.protonEventId), EventRetimePlanner.RETIME_TAG)
        calendarDao.getByProtonId(account.name, mapping.protonCalendarId)?.let {
            if (it.lastModelEventId != null) calendarDao.upsert(it.copy(lastModelEventId = null))
        }
        SyncLog.i(TAG, "stale_fixture $mode: row $eventId (event ${mapping.protonEventId}) holds it now, re-baselined and marked " +
            "to download again; next: \"sync ${account.name} calendar\", then \"stale-fixture ${account.name} $eventId show\"")
    }

    /** [millis] as an EXDATE value the provider reads (calendarcommon2, UTC): a date for an all-day series, else an instant. */
    private fun fixtureDateText(millis: Long, allDay: Boolean): String {
        val pattern = if (allDay) "yyyyMMdd" else "yyyyMMdd'T'HHmmss'Z'"
        return java.time.format.DateTimeFormatter.ofPattern(pattern).withZone(java.time.ZoneOffset.UTC)
            .format(java.time.Instant.ofEpochMilli(millis))
    }
}
