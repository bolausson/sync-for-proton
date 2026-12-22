package me.proton.sync.settings

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncLog
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.calendar.EventRemovalFailures
import me.proton.sync.calendar.SeriesLengths
import me.proton.sync.contacts.ContactRemovalFailures
import me.proton.sync.contacts.ContactUploadRefusals
import me.proton.sync.contacts.filter.FilterRemovalFailures
import me.proton.sync.db.SyncDatabase
import java.util.UUID

/**
 * Debug builds' verb for deletions made on Proton and applied to the phone (tools/debug/sync-debug.sh remote-removal,
 * through SyncSettingsActivity.handleDebugCommand; 2.2.10: "Delete from phone" kept until each removal is carried out,
 * related to B-020, and B-018 for the calendar). Reached only there, which refuses everything in a release build.
 *  - show: read-only, no network. For contacts, the calendar and the contact filter: the question waiting, the removals
 *    "Delete from phone" confirmed and not carried out yet, the kept count, an answer given before 2.2.10; the failures
 *    counted for removals (B-018's contacts, events, filter removals), each lasting notice's state, the event fault.
 *  - gone <android_event_id>[,...]: those mapped events of the account look deleted on Proton, as the churn fixture
 *    makes a feed look re-imported (calendar.ChurnFixture): each mapping and its row's _SYNC_ID (and the ORIGINAL_SYNC_ID
 *    of rows pointing at it) get a made-up id, through the sync-adapter uri so nothing is marked for upload, and the
 *    calendar's cursor is cleared. The next calendar sync downloads the real events again as new rows and treats the
 *    made-up ones as deleted on Proton: it removes them at once, or holds ten or more that are half the calendar for the
 *    question. Events the guard tracks by id keep theirs. Under the account's calendar sync lock. Sends nothing.
 *    Single events are the clean case: a series' overrides keep pointing at the made-up row.
 *  - fault <android_event_id>[,...] | fault off: removing those rows fails as a provider error would
 *    (EventRemovalFailures.debugFailing), until off or the app's process ends.
 * Logs ids and counts, never a title, a name or a calendar's name.
 */
internal object RemoteRemovalDebug {
    private const val TAG = "DebugCommand"

    fun run(context: Context, db: SyncDatabase, account: Account, intent: Intent, scope: CoroutineScope) {
        val mode = intent.getStringExtra("mode")
        val ids = intent.getStringExtra("ids").orEmpty()
        intent.removeExtra("mode")
        intent.removeExtra("ids")
        when (mode) {
            "show" -> show(context, account.name)
            "fault" -> fault(ids)
            "gone" -> scope.launch(Dispatchers.IO) {
                try {
                    gone(context, db, account, rowIds(ids))
                } catch (e: Exception) {
                    SyncLog.w(TAG, "remote_removal gone failed: ${e.javaClass.simpleName}")
                }
            }
            else -> SyncLog.w(TAG, "remote_removal ignored: mode must be show, gone or fault, not '$mode'")
        }
    }

    /** "12,15" to {12, 15}; anything that is not a row id is dropped. */
    internal fun rowIds(text: String): Set<Long> =
        text.split(',').mapNotNull { it.trim().toLongOrNull()?.takeIf { id -> id > 0 } }.toSet()

    private fun fault(ids: String) {
        if (ids == "off") {
            EventRemovalFailures.debugFailing = null
            SyncLog.i(TAG, "remote_removal fault off")
            return
        }
        val rows = rowIds(ids)
        if (rows.isEmpty()) {
            SyncLog.w(TAG, "remote_removal fault ignored: no row id in '$ids'")
            return
        }
        EventRemovalFailures.debugFailing = rows
        SyncLog.i(TAG, "remote_removal fault on for event rows $rows: removing them fails until off or the app restarts")
    }

    private fun show(context: Context, accountName: String) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        for (t in listOf(RemoteDeletionGuard.TYPE_CONTACTS, RemoteDeletionGuard.TYPE_CALENDAR, RemoteDeletionGuard.TYPE_CONTACTS_FILTER)) {
            val confirmed = RemoteDeletionGuard.confirmedIds(context, t, accountName)
            SyncLog.i(
                TAG,
                "remote_removal show '$accountName' $t: waiting ${RemoteDeletionGuard.pendingCount(context, t, accountName)}, " +
                    "confirmed with Delete from phone and not removed yet ${confirmed.size}${if (confirmed.isEmpty()) "" else " " + confirmed.sorted()}, " +
                    "kept ${RemoteDeletionGuard.keptIds(context, t, accountName).size}, Delete given before 2.2.10 " +
                    "${RemoteDeletionGuard.isApproved(context, t, accountName)}"
            )
        }
        val contacts = ContactUploadRefusals.parseStrikes(prefs.getString(SyncPreferences.contactRemoveStrikesKey(accountName), null))
        SyncLog.i(
            TAG,
            "remote_removal show '$accountName': contacts this phone could not remove (raw contact: failures) $contacts, " +
                "notice up ${SyncNotificationHelper.isContactRemovalsFailedShown(context, accountName)}, removal fault " +
                "${ContactRemovalFailures.debugFailing ?: "off"}; filter removals (raw contact: failures) " +
                "${FilterRemovalFailures.counts(prefs, accountName)}"
        )
        SyncLog.i(
            TAG,
            "remote_removal show '$accountName': events this phone could not remove (Proton id: failures) " +
                "${EventRemovalFailures.counts(prefs, accountName)}, given up ${EventRemovalFailures.givenUp(prefs, accountName)}, " +
                "notice up ${SyncNotificationHelper.isEventRemovalsFailedShown(context, accountName)}, event fault " +
                "${EventRemovalFailures.debugFailing ?: "off"}"
        )
    }

    /** The "gone" fixture, under the account's calendar sync lock: refused while a calendar sync of the account runs. */
    private fun gone(context: Context, db: SyncDatabase, account: Account, rows: Set<Long>) {
        if (rows.isEmpty()) {
            SyncLog.w(TAG, "remote_removal gone ignored: no row id given")
            return
        }
        var started = false
        SyncUtils.withSyncLock("calendar", account.name, TAG) {
            started = true
            runBlocking { rename(context, db, account, rows) }
        }
        if (!started) SyncLog.w(TAG, "remote_removal gone ignored: a calendar sync of '${account.name}' is running; try again after it")
    }

    /**
     * An event a calendar app saved in a shape the provider's clean-up leaves without a length gets it as Android keeps it
     * first (SeriesLengths, 2.2.10): row [row] of calendar [calendarId] and its single edits (ORIGINAL_SYNC_ID
     * [protonEventId]), which [rename] re-links. Its writes are the sync adapter's, which the provider tidies so, and a kept
     * row would show it so. Never throws: a row whose single edits cannot be read is converted alone.
     */
    private fun keepLengths(provider: ContentProviderClient, account: Account, row: Long, calendarId: Long, protonEventId: String) {
        val edits = try {
            provider.query(
                CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
                "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.ORIGINAL_SYNC_ID} = ?",
                arrayOf(calendarId.toString(), protonEventId), null
            )?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
        SeriesLengths.passRows(provider, account, listOf(row) + edits).takeIf { it.eventful }
            ?.let { SyncLog.i(TAG, "remote_removal gone: row $row and its single edits first: ${it.summary()}") }
    }

    private suspend fun rename(context: Context, db: SyncDatabase, account: Account, rows: Set<Long>) {
        val eventDao = db.calendarEventSyncDao()
        val calendarDao = db.calendarSyncDao()
        val gType = RemoteDeletionGuard.TYPE_CALENDAR
        val tracked = RemoteDeletionGuard.keptIds(context, gType, account.name) +
            RemoteDeletionGuard.pendingIds(context, gType, account.name) +
            RemoteDeletionGuard.confirmedIds(context, gType, account.name) +
            RemoteDeletionGuard.rekeyedIds(context, account.name)
        val client = context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY) ?: return
        client.use { provider ->
            val eventsUri = SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)
            val done = ArrayList<Long>()
            for (row in rows) {
                val mapping = eventDao.getByAndroidId(account.name, row)
                if (mapping == null || mapping.protonEventId in tracked) {
                    SyncLog.w(TAG, "remote_removal gone: row $row skipped (${if (mapping == null) "no mapping" else "the deletion guard tracks it"})")
                    continue
                }
                val androidCalId = calendarDao.getByProtonId(account.name, mapping.protonCalendarId)?.androidCalendarId
                if (androidCalId == null) {
                    SyncLog.w(TAG, "remote_removal gone: row $row skipped (its calendar has no mapping)")
                    continue
                }
                val madeUp = "removalfixture" + UUID.randomUUID().toString().replace("-", "").take(20)
                keepLengths(provider, account, row, androidCalId, mapping.protonEventId)
                // The mapping first, as the churn fixture does: a crash right after it leaves the real _SYNC_ID on a row
                // only the made-up mapping names, and the next sync downloads the real event again and removes that row.
                eventDao.renameEvent(account.name, mapping.protonEventId, madeUp)
                provider.update(
                    eventsUri,
                    ContentValues().apply { put(CalendarContract.Events._SYNC_ID, madeUp) },
                    "${CalendarContract.Events._ID} = ? AND ${CalendarContract.Events.CALENDAR_ID} = ?",
                    arrayOf(row.toString(), androidCalId.toString())
                )
                provider.update(
                    eventsUri,
                    ContentValues().apply { put(CalendarContract.Events.ORIGINAL_SYNC_ID, madeUp) },
                    "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.ORIGINAL_SYNC_ID} = ?",
                    arrayOf(androidCalId.toString(), mapping.protonEventId)
                )
                calendarDao.getByProtonId(account.name, mapping.protonCalendarId)?.let { calendarDao.upsert(it.copy(lastModelEventId = null)) }
                done += row
            }
            SyncLog.i(
                TAG,
                "remote_removal gone: event rows $done of '${account.name}' now carry made-up ids, as if deleted on Proton; " +
                    "the next calendar sync downloads the real events again and removes these rows, or asks about them; " +
                    "no sync requested"
            )
        }
    }
}
