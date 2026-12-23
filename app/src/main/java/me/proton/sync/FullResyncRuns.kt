package me.proton.sync

import android.content.Context
import androidx.preference.PreferenceManager

/**
 * Where the sync runs meet the full re-sync's record (FullResyncRecord, B-092, 2.2.10): read with its log lines, the
 * record a run starts under, the end after a clean run, and whether a run Android starts again counts as a re-sync's.
 * Every line names the record's id, its type and direction, never an entry.
 */
internal object FullResyncRuns {

    private fun prefs(context: Context) = PreferenceManager.getDefaultSharedPreferences(context)

    /** How long ago [at] was, in whole minutes, for log lines. */
    fun minutesAgo(at: Long, now: Long = System.currentTimeMillis()): Long = (now - at) / 60_000

    /**
     * The open record of [type] for [accountName], read where a run decides, whatever started it. One whose time is up is
     * removed here, with a line under [tag]: its remaining entries sync as in any sync.
     */
    fun open(context: Context, accountName: String, type: String, tag: String): FullResyncRecord.Record? {
        val now = System.currentTimeMillis()
        val found = FullResyncRecord.lookup(prefs(context), accountName, type, now)
        found.expired?.let {
            SyncLog.i(
                tag,
                "Full re-sync record ${it.id} ($type, ${it.directionLabel}) of $accountName " + expiredWhy(it, now) +
                    ": what it had prepared syncs as in any sync from now on"
            )
        }
        return found.record
    }

    /**
     * Why [r] no longer applies at [now], for the log: its time is up, or the clock was set back more than
     * FullResyncRecord.CLOCK_SLACK_MS since its preparation (finding F3 of the B-092 review, 2.2.10), which used to read as
     * "expired" a negative number of minutes ago.
     */
    internal fun expiredWhy(r: FullResyncRecord.Record, now: Long): String =
        if (now < r.expiresAt) "ended: the phone's clock was set back, it now reads ${minutesAgo(now, r.createdAt)} min before the preparation"
        else "expired ${minutesAgo(r.expiresAt, now)} min ago"

    /**
     * The id of the record a run of [type] starts under, or null: only that record can end after the run
     * ([endAfterCleanRun]), and only while one is open does a forced run keep its soft error for Android's retry.
     */
    fun idAtStart(context: Context, accountName: String, type: String, tag: String): String? {
        val r = open(context, accountName, type, tag) ?: return null
        SyncLog.i(
            tag,
            "Full re-sync record ${r.id} ($type, ${r.directionLabel}) of $accountName is open: prepared " +
                "${minutesAgo(r.createdAt)} min ago, " +
                (r.readyAt?.let { "ready ${minutesAgo(it)} min ago" } ?: "its preparation has not finished") +
                "; this sync applies its rules entry by entry"
        )
        return r.id
    }

    /**
     * After a clean run of [type] for [accountName] that started at [runStartedMs] under record [seenAtStart]: the record
     * ends when it is still that one and was ready before the run started, a Local to Remote one only once none of the
     * rows it prepared that the run's upload took and could not send still waits to go up as its own ([preparedLeft], the
     * calendar's: FullResyncCalendar.preparedLeft; FullResyncRecord.endAfterCleanRun, 2.2.10, review findings
     * R2-RECORD-END and RV-1 of the round-2 merge), with a line under [tag] either way.
     */
    fun endAfterCleanRun(
        context: Context,
        accountName: String,
        type: String,
        seenAtStart: String?,
        runStartedMs: Long,
        tag: String,
        preparedLeft: (FullResyncRecord.Record) -> Int? = { 0 },
    ) {
        val after = FullResyncRecord.endAfterCleanRun(prefs(context), accountName, type, seenAtStart, runStartedMs, preparedLeft) ?: return
        val r = after.record
        if (!after.ended) {
            val now = System.currentTimeMillis()
            SyncLog.i(
                tag,
                "Full re-sync record ${r.id} ($type, ${r.directionLabel}) of $accountName stays after this clean sync: " +
                    (after.left?.let { "$it event(s) it prepared that this sync's upload could not send still wait to go up" }
                        ?: "the events it prepared could not be read, or a calendar waits for its key") +
                    "; they go up as its own, with no emails, until a clean sync finds none left or it expires in " +
                    "${minutesAgo(now, r.expiresAt)} min"
            )
            return
        }
        SyncLog.i(
            tag,
            "Full re-sync record ${r.id} ($type, ${r.directionLabel}) of $accountName ended: this clean sync " +
                "finished what it had prepared ${minutesAgo(r.createdAt)} min ago"
        )
    }

    /**
     * Whether a manual run of [type] that carries the force flag ([forceFlag]) is a re-sync's (FullResyncRules
     * .countsAsForced): only while a record of its type is open. Read only for a flagged run.
     */
    fun countsAsForced(context: Context, accountName: String, type: String, forceFlag: Boolean, tag: String): Boolean =
        FullResyncRules.countsAsForced(forceFlag, forceFlag && open(context, accountName, type, tag) != null)
}
