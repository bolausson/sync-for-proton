package me.proton.sync.settings

import android.accounts.Account
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.proton.sync.FullResyncPreparation
import me.proton.sync.FullResyncRecord
import me.proton.sync.FullResyncRuns
import me.proton.sync.SyncLog
import me.proton.sync.calendar.FullResyncCalendar
import me.proton.sync.calendar.ResyncFingerprint

/**
 * Debug builds' resync-record verb (tools/debug/sync-debug.sh resync-record, through
 * SyncSettingsActivity.handleDebugCommand; B-092, 2.2.10): the full re-sync records of an account (FullResyncRecord), per
 * type of the section. show = read-only: each record as stored (direction, id, ages, expiry, group states) and, for a
 * calendar record, how many event rows carry its stamp, how many of them are still as stamped, how many are dirty, and
 * how many dirty or deleted ones would still go up as the re-sync's (FullResyncCalendar.preparedLeft without a run: a clean
 * sync keeps the record while its upload took one of those and could not send it, never for one held for an answer);
 * age <hours> = every time of the record moved that far into the past (the expiry test: 170 hours is past the 7 days);
 * clear = the record removed, as if its job were done. Requests no sync and sends nothing. Logs ids and counts, never
 * a title or a name.
 */
internal object ResyncRecordDebug {
    private const val TAG = "DebugCommand"

    fun run(context: Context, account: Account, section: String, intent: Intent, scope: CoroutineScope) {
        val mode = intent.getStringExtra("mode")
        val hours = intent.getStringExtra("hours")
        intent.removeExtra("mode")
        intent.removeExtra("hours")
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val types = FullResyncPreparation.typesOf(section)
        when (mode) {
            "show" -> scope.launch(Dispatchers.IO) {
                for (type in types) {
                    try {
                        show(context, account, type, FullResyncRecord.peek(prefs, account.name, type))
                    } catch (e: Exception) {
                        SyncLog.w(TAG, "resync_record show $type failed: ${e.javaClass.simpleName}")
                    }
                }
            }
            "age" -> {
                val by = hours?.toLongOrNull()?.takeIf { it in 1..10_000 }
                if (by == null) {
                    SyncLog.w(TAG, "resync_record age ignored: hours must be a number from 1 to 10000, not '$hours'")
                    return
                }
                for (type in types) {
                    val moved = FullResyncRecord.age(prefs, account.name, type, by)
                    SyncLog.i(
                        TAG,
                        "resync_record age '${account.name}' $type: " + (moved?.let {
                            "record ${it.id} now prepared ${FullResyncRuns.minutesAgo(it.createdAt) / 60} h ago, " +
                                (if (FullResyncRecord.live(it, System.currentTimeMillis())) "still open" else "expired: the next sync of the type removes it")
                        } ?: "no record")
                    )
                }
            }
            "clear" -> for (type in types) {
                val gone = FullResyncRecord.clear(prefs, account.name, type)
                SyncLog.i(TAG, "resync_record clear '${account.name}' $type: " + (gone?.let { "record ${it.id} (${it.directionLabel}) removed" } ?: "no record"))
            }
            else -> SyncLog.w(TAG, "resync_record: mode must be show, age or clear, not '$mode'")
        }
    }

    /** One record's line, and for a calendar record its stamped rows. */
    private fun show(context: Context, account: Account, type: String, r: FullResyncRecord.Record?) {
        if (r == null) {
            SyncLog.i(TAG, "resync_record show '${account.name}' $type: no record")
            return
        }
        val now = System.currentTimeMillis()
        val expiry = if (FullResyncRecord.live(r, now)) "expires in ${(r.expiresAt - now) / 3_600_000} h"
        else "expired: the next sync of the type removes it"
        SyncLog.i(
            TAG,
            "resync_record show '${account.name}' $type: record ${r.id}, ${r.directionLabel}, prepared " +
                "${FullResyncRuns.minutesAgo(r.createdAt, now)} min ago, " +
                (r.readyAt?.let { "ready ${FullResyncRuns.minutesAgo(it, now)} min ago" } ?: "preparation not finished") +
                ", $expiry, ${r.groups.size} contact group state(s)"
        )
        if (type == FullResyncRecord.TYPE_CALENDAR && r.localToRemote) showStamps(context, account, r)
    }

    /** How many event rows of the account carry [r]'s stamp, are still as stamped, and are dirty. */
    private fun showStamps(context: Context, account: Account, r: FullResyncRecord.Record) {
        val client = context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY) ?: run {
            SyncLog.w(TAG, "resync_record show: the calendar provider is not available")
            return
        }
        client.use { provider ->
            val calIds = FullResyncCalendar.calendarIds(provider, account)
            if (calIds.isEmpty()) {
                SyncLog.i(TAG, "resync_record show: '${account.name}' has no calendar on this phone")
                return
            }
            val q = ResyncFingerprint.queryOf(provider)
            val states = ResyncFingerprint.readStates(
                q, "${CalendarContract.Events.CALENDAR_ID} IN (${calIds.joinToString(",") { "?" }})", calIds.map { it.toString() }.toTypedArray()
            )
            val stamped = states.filter { FullResyncRecord.stampOf(it.stamp)?.first == r.id }
            val prints = ResyncFingerprint.fingerprints(q, stamped)
            val unchanged = stamped.count { FullResyncRecord.stampOf(it.stamp)?.second == prints[it.id] }
            val dirty = HashSet<Long>()
            provider.query(
                CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
                "${CalendarContract.Events.CALENDAR_ID} IN (${calIds.joinToString(",") { "?" }}) AND ${CalendarContract.Events.DIRTY} = 1",
                calIds.map { it.toString() }.toTypedArray(), null
            )?.use { c -> while (c.moveToNext()) dirty.add(c.getLong(0)) }
            // What the record's end reads after a clean run, of every row: no run says which its upload took (review findings
            // R2-RECORD-END and RV-1, FullResyncCalendar.preparedLeft).
            val left = FullResyncCalendar.preparedLeft(provider, account, r, took = null)
            SyncLog.i(
                TAG,
                "resync_record show '${account.name}' calendar: ${states.size} event row(s); ${stamped.size} carry record " +
                    "${r.id}'s stamp, $unchanged of them still as stamped; ${stamped.count { it.id in dirty }} stamped and " +
                    "${dirty.size} in all still dirty; $left would still go up as the re-sync's (a clean sync keeps the " +
                    "record while its upload took one of them and could not send it; one held for an answer keeps nothing)"
            )
        }
    }
}
