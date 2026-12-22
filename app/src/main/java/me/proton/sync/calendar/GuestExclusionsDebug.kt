package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentUris
import android.content.Context
import android.provider.CalendarContract
import me.proton.sync.SyncLog
import me.proton.sync.db.daos.CalendarEventSyncDao

/**
 * The guest_exclusions debug command (2.2.10, GuestExclusions), reached only from SyncSettingsActivity.handleDebugCommand,
 * which refuses everything in a release build. Read-only and without the network: for every series of [Account] this
 * account was invited to (its mapping's IsOrganizer 0), the occurrences it keeps deleted on this phone (marked rows), how
 * many of them its EXDATE column holds, the deleted occurrences still waiting for the upload, and its single edits with
 * their state on the phone. Logs ids, occurrence starts (UTC) and counts under "DebugCommand", never a title. Call it off
 * the main thread.
 */
internal object GuestExclusionsDebug {
    private const val TAG = "DebugCommand"

    suspend fun show(context: Context, account: Account, dao: CalendarEventSyncDao) {
        val mappings = dao.getAllMappedByAccount(account.name).filter { GuestExclusions.isGuestCopy(it.cachedIsOrganizer) }
        val client = context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY) ?: run {
            SyncLog.w(TAG, "guest_exclusions: the calendar provider is not available")
            return
        }
        var series = 0
        var keptTotal = 0
        var pendingTotal = 0
        client.use { provider ->
            for (m in mappings) {
                val rowId = m.androidEventId ?: continue
                val row = provider.query(
                    ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, rowId),
                    arrayOf(
                        CalendarContract.Events.CALENDAR_ID, CalendarContract.Events.EXDATE, CalendarContract.Events.EVENT_TIMEZONE,
                        CalendarContract.Events.STATUS, CalendarContract.Events.DIRTY, CalendarContract.Events.DELETED,
                        CalendarContract.Events.RRULE, CalendarContract.Events.RDATE, CalendarContract.Events.ALL_DAY,
                        CalendarContract.Events.ORIGINAL_ID, CalendarContract.Events.ORIGINAL_SYNC_ID
                    ),
                    null, null, null
                )?.use { c ->
                    if (!c.moveToFirst()) null
                    else arrayOf(
                        c.getLong(0).toString(), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5),
                        c.getString(6), c.getString(7), c.getString(8), c.getString(9), c.getString(10)
                    )
                }
                if (row == null) {
                    SyncLog.i(TAG, "guest_exclusions: event ${m.protonEventId.take(12)} maps row $rowId, which is not on the phone")
                    continue
                }
                // A single edit by its row, then its mapping (GuestExclusions.isSingleEdit): one last written before 1.6.13
                // records no RECURRENCE-ID (review finding F3 of round 7).
                if (GuestExclusions.isSingleEdit(row[9]?.toLongOrNull(), row[10], m.cachedRecurrenceId)) {
                    SyncLog.i(
                        TAG,
                        "guest_exclusions: single edit ${m.protonEventId.take(12)} row $rowId: status=${row[3] ?: "none"} " +
                            "dirty=${row[4]} deleted=${row[5]}"
                    )
                    continue
                }
                if (row[6].isNullOrBlank() && row[7].isNullOrBlank()) continue
                series++
                val kept = GuestExclusions.readKept(provider, row[0]!!.toLong(), rowId, m.protonEventId).orEmpty()
                val pending = GuestExclusions.readPending(provider, rowId).orEmpty()
                val zone = ICalUtils.normalizeTimezone(row[2] ?: "UTC")
                val held = GuestExclusions.instantsOf(row[1], zone, row[8] == "1")
                keptTotal += kept.size
                pendingTotal += pending.size
                if (kept.isEmpty() && pending.isEmpty()) continue
                SyncLog.i(
                    TAG,
                    "guest_exclusions: series ${m.protonEventId.take(12)} row $rowId: ${kept.size} kept deleted on this phone " +
                        kept.joinToString(", ", "[", "]") { java.time.Instant.ofEpochMilli(it.instance).toString() } +
                        " (${kept.count { it.instance in held }} of them in its EXDATE column, which holds ${GuestExclusions.values(row[1]).size} value(s)); " +
                        "${pending.size} deleted occurrence(s) waiting for the upload " +
                        pending.joinToString(", ", "[", "]") {
                            java.time.Instant.ofEpochMilli(it.instance).toString() + if (it.onProton) " single edit" else ""
                        }
                )
            }
        }
        SyncLog.i(
            TAG,
            "guest_exclusions for '${account.name}': $series repeating invitation(s), $keptTotal occurrence(s) kept deleted on " +
                "this phone, $pendingTotal waiting for the upload (Proton keeps no guest's deletion of a plain occurrence)"
        )
    }
}
