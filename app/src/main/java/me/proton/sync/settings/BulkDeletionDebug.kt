package me.proton.sync.settings

import android.accounts.Account
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncScheduling
import me.proton.sync.SyncUtils
import me.proton.sync.calendar.BulkDeletionGuard
import me.proton.sync.calendar.BulkDeletionReceiver
import me.proton.sync.calendar.DeletionPassRefusals
import me.proton.sync.db.SyncDatabase

/**
 * Debug builds' verbs for the question about a large deletion made on the phone (BulkDeletionGuard; B-020, 2.2.10),
 * through SyncSettingsActivity.handleDebugCommand. [answer] (tools/debug/sync-debug.sh bulk-deletion): show, read-only
 * and without the network, or the notification's "Delete on Proton" and "Keep on Proton" through its own receiver,
 * which then asks for the calendar sync as the buttons do. [vanish] (event-vanish): the fault the guard is there for,
 * mapped events gone from the phone without a tombstone, as when the calendar provider loses rows, so the next calendar
 * sync's deletion pass sends their deletions to Proton or holds a large one for the question. [simulateVanished]: the
 * debug section's "Simulate vanished events" button, the same fault for a whole calendar. Both remove mapped rows only
 * ([mappedRows]). Logs ids and counts, never a title or a calendar's name.
 */
internal object BulkDeletionDebug {
    private const val TAG = "DebugCommand"

    fun answer(context: Context, db: SyncDatabase, account: Account, intent: Intent, scope: CoroutineScope) {
        val mode = intent.getStringExtra("mode")
        intent.removeExtra("mode")
        when (mode) {
            "show" -> scope.launch(Dispatchers.IO) {
                try {
                    show(context, db, account.name)
                } catch (e: Exception) {
                    SyncLog.w(TAG, "bulk_deletion show failed: ${e.javaClass.simpleName}")
                }
            }
            "delete", "keep" -> {
                val waiting = BulkDeletionGuard.pendingCount(context, account.name)
                SyncLog.i(TAG, "bulk_deletion $mode for '${account.name}': $waiting deletion(s) waiting, pressing the notification's button")
                BulkDeletionReceiver().onReceive(context, Intent(
                    if (mode == "delete") BulkDeletionReceiver.ACTION_DELETE else BulkDeletionReceiver.ACTION_KEEP
                ).apply {
                    putExtra(BulkDeletionReceiver.EXTRA_ACCOUNT_NAME, account.name)
                    putExtra(BulkDeletionReceiver.EXTRA_NOTIFICATION_ID, SyncNotificationHelper.bulkDeletionNotificationId(account.name))
                })
            }
            else -> SyncLog.w(TAG, "bulk_deletion ignored: mode must be show, delete or keep, not '$mode'")
        }
    }

    /** The question, its answer and the confirmed deletions, each with what the deletion pass counted for it. */
    private suspend fun show(context: Context, db: SyncDatabase, accountName: String) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val held = BulkDeletionGuard.heldIds(context, accountName)
        val confirmed = BulkDeletionGuard.confirmedIds(context, accountName)
        val legacy = BulkDeletionGuard.legacyApproval(context, accountName)
        SyncLog.i(
            TAG,
            "bulk_deletion show '$accountName': waiting ${BulkDeletionGuard.pendingCount(context, accountName)} " +
                "(${held.size} by id) in ${BulkDeletionGuard.heldCalendars(context, accountName).size} calendar(s), prompt shown " +
                "${SyncNotificationHelper.isBulkDeletionPromptShowing(context, accountName)}, Keep on Proton waiting for the " +
                "next sync ${BulkDeletionGuard.restoreRequested(context, accountName)}, an answer to a question asked " +
                "before 2.2.10 ${legacy?.let { "for ${it.size} calendar(s)" } ?: "none"}; confirmed and not taken by Proton yet ${confirmed.size}"
        )
        val dao = db.calendarEventSyncDao()
        for (id in confirmed.sorted()) {
            val row = dao.getByProtonId(accountName, id)?.androidEventId
            val (refusals, rejections) = DeletionPassRefusals.countsOf(prefs, accountName, id)
            SyncLog.i(TAG, "  confirmed $id: mapped row ${row ?: "none"}, pass refusals $refusals, rejections $rejections")
        }
        for (id in held.sorted().take(50)) SyncLog.i(TAG, "  held $id")
        if (held.size > 50) SyncLog.i(TAG, "  ... and ${held.size - 50} more held")
    }

    /**
     * Test fixture: the account's mapped events among the rows [intent] names (ids, a comma list of phone row ids), or
     * every mapped event of its calendar whose name matches (calendar: equal, ignoring case, else the only one that
     * contains it), deleted from the phone as the sync adapter does: no tombstone, nothing sent, the mappings kept. A row
     * without a mapping exists nowhere else and is never touched. Requests no sync, so a refusal can be armed first
     * (refusal-fixture). It can take single events, for the deletion pass's refusals of one event (B-030). With
     * tombstone they are deleted as a calendar app deletes an event instead (DELETED and DIRTY set), so the next upload
     * sends each deletion (EventDeletionFailures' path). With button, the calendar goes through the debug section's
     * "Simulate vanished events" button's own code instead ([simulateVanished]), which then asks for the calendar sync.
     */
    fun vanish(context: Context, db: SyncDatabase, account: Account, intent: Intent, scope: CoroutineScope) {
        val ids = intent.getStringExtra("ids")
        val namePart = intent.getStringExtra("calendar")
        val tombstone = intent.getBooleanExtra("tombstone", false)
        val button = intent.getBooleanExtra("button", false)
        intent.removeExtra("ids")
        intent.removeExtra("calendar")
        intent.removeExtra("tombstone")
        intent.removeExtra("button")
        scope.launch(Dispatchers.IO) {
            try {
                if (button) {
                    val calendar = namePart?.takeIf { it.isNotBlank() }?.let { calendarRow(context, account, it) } ?: run {
                        SyncLog.w(TAG, "event_vanish button ignored: no single calendar of '${account.name}' matches the name given")
                        return@launch
                    }
                    val done = simulateVanished(context, db, account, calendar)
                    SyncLog.i(
                        TAG,
                        "event_vanish button for '${account.name}', calendar row $calendar: ${describe(done, "removed without a tombstone")}; " +
                            "the calendar sync is asked for, as the button does"
                    )
                    return@launch
                }
                val rows = when {
                    !ids.isNullOrBlank() -> ids.split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()
                        .let { accountRows(context, account, "${CalendarContract.Events._ID} IN (${it.joinToString(",") { "?" }})", it.map(Long::toString)) }
                    !namePart.isNullOrBlank() -> {
                        val calendar = calendarRow(context, account, namePart) ?: run {
                            SyncLog.w(TAG, "event_vanish ignored: no single calendar of '${account.name}' matches the name given")
                            return@launch
                        }
                        SyncLog.i(TAG, "event_vanish: calendar row $calendar")
                        accountRows(context, account, "${CalendarContract.Events.CALENDAR_ID} = ?", listOf(calendar.toString()))
                    }
                    else -> {
                        SyncLog.w(TAG, "event_vanish ignored: give phone row ids or a calendar's name")
                        return@launch
                    }
                }
                val done = removeMappedRows(context, db, account, rows, tombstone)
                val how = if (tombstone) "deleted as a calendar app deletes them (tombstones)" else "removed without a tombstone"
                SyncLog.i(
                    TAG,
                    "event_vanish for '${account.name}': ${describe(done, how)}. The next calendar sync deletes them on " +
                        "Proton" + if (tombstone) "" else " or asks about a large deletion"
                )
            } catch (e: Exception) {
                SyncLog.w(TAG, "event_vanish failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** What a vanish did: the rows [removed], the mapped rows taken ([gone], sorted), the [unmapped] ones it left. */
    class Vanished(val removed: Int, val gone: List<Long>, val unmapped: Int)

    /**
     * The rows among [rows] that a vanish may remove: those a mapping names ([mappedRowIds]), sorted, each once
     * (2.2.10). A row without a mapping exists only on this phone (never uploaded yet, or a new event held in a shared
     * calendar, waiting or kept there), and no sync could bring it back; until 2.2.10 the "Simulate vanished events"
     * button removed those too.
     */
    fun mappedRows(rows: Collection<Long>, mappedRowIds: Set<Long>): List<Long> =
        rows.filter { it in mappedRowIds }.distinct().sorted()

    /**
     * Removes [account]'s rows among [rows] that a mapping names ([mappedRows]), as the sync adapter removes rows (gone
     * for good, no tombstone), or with [tombstone] as a calendar app deletes them (Android marks them deleted and
     * dirty). The mappings stay.
     */
    private suspend fun removeMappedRows(context: Context, db: SyncDatabase, account: Account, rows: Set<Long>, tombstone: Boolean): Vanished {
        val mapped = HashSet<Long>()
        for (chunk in rows.toList().chunked(400)) {
            db.calendarEventSyncDao().getByAndroidIds(account.name, chunk).mapNotNullTo(mapped) { it.androidEventId }
        }
        val gone = mappedRows(rows, mapped)
        val uri = if (tombstone) CalendarContract.Events.CONTENT_URI
        else SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)
        var removed = 0
        for (chunk in gone.chunked(400)) {
            removed += context.contentResolver.delete(
                uri,
                "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }})",
                chunk.map(Long::toString).toTypedArray()
            )
        }
        return Vanished(removed, gone, rows.size - gone.size)
    }

    /**
     * The debug section's "Simulate vanished events" button (SyncSettingsActivity.showSimulateVanishedDialog) for the
     * calendar row [calendarId] of [account], and the event-vanish verb's button mode: every mapped row of the
     * calendar removed as the sync adapter removes rows, also one deleted on the phone whose deletion has not gone up
     * yet (as the provider losing the calendar's rows would take it), the mappings kept; then the calendar sync, whose
     * deletion pass finds the whole calendar gone and holds it for the question about a large deletion (only a deletion
     * the user confirmed for Proton before still goes, BulkDeletionGuard.planCalendar). Since 2.2.10 the mapped rows
     * only: the button deleted every row of the calendar, so a test phone lost the events that exist only there (never
     * uploaded, or held in a shared calendar, waiting or kept), which no sync brings back.
     */
    suspend fun simulateVanished(context: Context, db: SyncDatabase, account: Account, calendarId: Long): Vanished {
        val done = removeMappedRows(context, db, account, calendarRows(context, account, calendarId), tombstone = false)
        val bundle = SyncScheduling.userSyncExtras(context, account.name, userSyncNow = true)
        ContentResolver.requestSync(account, SyncConstants.AUTHORITY_CALENDAR, bundle)
        return done
    }

    /** "<removed> row(s) <how>, their mappings kept (<ids>); <unmapped> row(s) without a mapping left alone". */
    private fun describe(done: Vanished, how: String): String =
        "${done.removed} row(s) $how, their mappings kept (${done.gone.take(20).joinToString(",")}" +
            "${if (done.gone.size > 20) ",..." else ""}); ${done.unmapped} row(s) without a mapping left alone"

    /** The ids of [account]'s event rows that [selection] picks (live ones, not tombstones). */
    private fun accountRows(context: Context, account: Account, selection: String, args: List<String>): Set<Long> {
        if (args.isEmpty()) return emptySet()
        val out = HashSet<Long>()
        context.contentResolver.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(CalendarContract.Events._ID),
            "$selection AND ${CalendarContract.Events.ACCOUNT_NAME} = ? AND ${CalendarContract.Events.ACCOUNT_TYPE} = ? AND " +
                "${CalendarContract.Events.DELETED} = 0",
            (args + listOf(account.name, account.type)).toTypedArray(),
            null
        )?.use { c -> while (c.moveToNext()) out.add(c.getLong(0)) }
        return out
    }

    /** Every row of [account]'s calendar [calendarId], also one deleted on the phone and not uploaded yet. */
    private fun calendarRows(context: Context, account: Account, calendarId: Long): Set<Long> {
        val out = HashSet<Long>()
        context.contentResolver.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(CalendarContract.Events._ID),
            "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.ACCOUNT_NAME} = ? AND " +
                "${CalendarContract.Events.ACCOUNT_TYPE} = ?",
            arrayOf(calendarId.toString(), account.name, account.type),
            null
        )?.use { c -> while (c.moveToNext()) out.add(c.getLong(0)) }
        return out
    }

    /** [account]'s calendar row whose name equals [part] (ignoring case), else the only one containing it; null if none or several. */
    private fun calendarRow(context: Context, account: Account, part: String): Long? {
        val rows = ArrayList<Pair<Long, String>>()
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME),
            "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
            arrayOf(account.name, account.type),
            null
        )?.use { c -> while (c.moveToNext()) rows.add(c.getLong(0) to c.getString(1).orEmpty()) }
        rows.filter { it.second.equals(part, ignoreCase = true) }.singleOrNull()?.let { return it.first }
        return rows.filter { it.second.contains(part, ignoreCase = true) }.singleOrNull()?.first
    }
}
