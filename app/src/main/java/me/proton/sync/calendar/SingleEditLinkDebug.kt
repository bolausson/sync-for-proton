package me.proton.sync.calendar

import android.accounts.Account
import android.content.Context
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncLog
import me.proton.sync.db.daos.CalendarEventSyncDao

/**
 * The single_edit_link debug command (B-038, G11), reached only from SyncSettingsActivity.handleDebugCommand, which refuses
 * everything in a release build. Logs under "DebugCommand"; ids and times only. Sends nothing, requests no sync. Off the main thread.
 */
internal object SingleEditLinkDebug {
    private const val TAG = "DebugCommand"

    /**
     * No [eventId]: read-only, how many mapped events belong to series with changed occurrences, and each occurrence the next
     * calendar sync would link ([SingleEditLinks.plan]). With one: a fixture, the link of that changed occurrence taken off its row, as a
     * version before 2.3.2 left one that came down before its series, so both the row and the series' own occurrence show; the
     * next calendar sync links it again, unchanged on Proton or not. Only a row the sync would link again: linked now, and its
     * series on the phone.
     */
    suspend fun run(context: Context, account: Account, dao: CalendarEventSyncDao, eventId: Long?) {
        val client = context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY) ?: return
        client.use { provider ->
            val mapped = dao.seriesMappings(account.name)
            val rows = SingleEditLinks.readLinked(ResyncFingerprint.queryOf(provider), mapped)
            val gone = RemoteDeletionGuard.unappliedIds(context, RemoteDeletionGuard.TYPE_CALENDAR, account.name) +
                RemoteDeletionGuard.rekeyedIds(context, account.name)
            if (eventId == null) {
                val missing = SingleEditLinks.plan(mapped, rows, gone)
                SyncLog.i(TAG, "single_edit_link: ${mapped.size} mapped event(s) of series with changed occurrences on '${account.name}', " +
                    "${mapped.count { it.recurrenceId != null }} of them changed occurrences, ${missing.size} without their link")
                for (link in missing) SyncLog.i(TAG, "single_edit_link: row ${link.rowId} belongs to series row ${link.seriesRow}, occurrence ${link.occurrence.millis}")
                return
            }
            val row = rows[eventId]
            val again = row != null && row.originalSyncId != null &&
                SingleEditLinks.plan(mapped, rows + (eventId to row.copy(originalId = null, originalSyncId = null, replaces = null)), gone).any { it.rowId == eventId }
            if (!again) {
                SyncLog.w(TAG, "single_edit_link ignored: row $eventId is no clean, linked changed occurrence of a series of '${account.name}' on this phone")
                return
            }
            val written = EventExpansion.update(provider, account, eventId) {
                mapOf(Events.ORIGINAL_ID to null, Events.ORIGINAL_SYNC_ID to null, Events.ORIGINAL_INSTANCE_TIME to null, Events.ORIGINAL_ALL_DAY to null)
            }
            SyncLog.i(TAG, "single_edit_link: row $eventId " + if (written > 0) "lost its link to its series; the next calendar sync gives it back" else "not written (changed meanwhile)")
        }
    }
}
